package tv.telegram.td

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi

class TdMediaRepository(
    private val client: TdClient = TdClient,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
) {

    private val _currentChatId = MutableStateFlow<Long?>(null)
    val currentChatId: StateFlow<Long?> = _currentChatId.asStateFlow()

    private val _items = MutableStateFlow<List<MediaItem>>(emptyList())
    val items: StateFlow<List<MediaItem>> = _items.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _loadingMore = MutableStateFlow(false)
    val loadingMore: StateFlow<Boolean> = _loadingMore.asStateFlow()

    private val _exhausted = MutableStateFlow(false)
    val exhausted: StateFlow<Boolean> = _exhausted.asStateFlow()

    private val knownMessageIds = HashSet<Long>()

    private var oldestFetchedMessageId: Long = 0L

    private var currentFilter: MediaFilter = MediaFilter.All

    init {
        scope.launch {
            client.updates.collect { obj -> dispatch(obj) }
        }
    }

    private fun dispatch(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateNewMessage -> handleNewMessage(obj.message)

            else -> {  }
        }
    }

    private fun handleNewMessage(message: TdApi.Message) {
        val chatId = _currentChatId.value ?: return
        if (message.chatId != chatId) return
        val item = parseMessage(message, chatId) ?: return
        if (!item.matches(currentFilter)) return
        val albumId = message.mediaAlbumId
        if (albumId != 0L) {
            val idx = _items.value.indexOfFirst { it.albumId == albumId }
            if (idx >= 0) {
                val updated = _items.value.toMutableList()
                val cur = updated[idx]
                updated[idx] = cur.copy(
                    albumSize = cur.albumSize + 1,
                    albumMembers = cur.albumMembers + item,
                )
                _items.value = updated
                knownMessageIds.add(item.messageId)
                return
            }
        }
        if (knownMessageIds.add(item.messageId)) {
            _items.value = listOf(item) + _items.value
        }
    }

    suspend fun openAndLoad(
        chatId: Long,
        filter: MediaFilter = MediaFilter.All,
        limit: Int = 100,
    ) {
        Log.i(TAG, "openAndLoad(chatId=$chatId, limit=$limit)")
        _currentChatId.value = chatId
        _items.value = emptyList()
        knownMessageIds.clear()
        oldestFetchedMessageId = 0L
        currentFilter = filter
        _loaded.value = false
        _exhausted.value = false
        _error.value = null

        client.send(TdApi.OpenChat(chatId))

        val resp = when (
            val r = client.execute(
                TdApi.SearchChatMessages(
                    chatId, null, "", null, 0L, 0, limit,
                    filter.searchFilter(),
                ),
                timeoutMs = 10_000L,
            )
        ) {
            is TdResult.Ok -> r.value
            is TdResult.TdError -> { _error.value = "Error: ${r.message}"; _loaded.value = true; return }
            is TdResult.Timeout -> { _error.value = "Loading timed out. Press OK to retry."; _loaded.value = true; return }
            is TdResult.TransportError -> { _error.value = "Error: ${r.cause.message}"; _loaded.value = true; return }
        }
        if (resp !is TdApi.FoundChatMessages) {
            Log.w(TAG, "searchChatMessages returned ${resp.javaClass.simpleName}")
            _error.value = "Error: unexpected response ${resp.javaClass.simpleName}"
            _loaded.value = true
            return
        }
        val raw = resp.messages.toMutableList()
        completeTrailingAlbum(chatId, raw)
        oldestFetchedMessageId = raw.lastOrNull()?.id ?: 0L
        val items = groupAlbums(raw, chatId).filter { it.matches(filter) }
        Log.i(TAG, "Loaded ${items.size} items (albums collapsed) from ${raw.size} messages (page 1, filter=$filter)")
        _items.value = items
        knownMessageIds.addAll(items.map { it.messageId })
        _loaded.value = true
        if (resp.messages.isEmpty()) {
            _exhausted.value = true
        }

        var extraPages = 0
        while (_items.value.isEmpty() && !_exhausted.value && extraPages < 3) {
            extraPages++
            loadMore(limit)
        }

        val newestId = resp.messages.firstOrNull()?.id
        if (newestId != null) {
            client.send(TdApi.ViewMessages(chatId, longArrayOf(newestId), null, true))
            Log.i(TAG, "openAndLoad: marked chat $chatId read (newest msg $newestId)")
        }
    }

    suspend fun loadMore(limit: Int = 100) {
        if (_loadingMore.value) {
            Log.d(TAG, "loadMore: already in flight")
            return
        }
        val chatId = _currentChatId.value
        if (chatId == null) {
            Log.w(TAG, "loadMore: no current chat")
            return
        }
        if (_exhausted.value) {
            Log.d(TAG, "loadMore: already exhausted")
            return
        }
        val current = _items.value
        if (current.isEmpty() && oldestFetchedMessageId == 0L) {
            Log.w(TAG, "loadMore: no items yet; call openAndLoad first")
            return
        }
        _loadingMore.value = true
        Log.i(
            TAG,
            "loadMore: start chat=$chatId cursor=$oldestFetchedMessageId items=${current.size} filter=$currentFilter",
        )
        try {
            var extraPages = 0
            while (true) {
                val cursor = if (oldestFetchedMessageId != 0L) {
                    oldestFetchedMessageId
                } else {
                    _items.value.lastOrNull()?.messageId ?: 0L
                }
                val resp = client.execute(
                    TdApi.SearchChatMessages(
                        chatId, null, "", null, cursor, 0, limit,
                        currentFilter.searchFilter(),
                    ),
                    timeoutMs = 10_000L,
                ).valueOrNull<TdApi.FoundChatMessages>()
                if (resp == null) {
                    Log.w(TAG, "loadMore: searchChatMessages failed")
                    return
                }
                val raw = resp.messages.toMutableList()
                completeTrailingAlbum(chatId, raw)
                if (raw.isNotEmpty()) oldestFetchedMessageId = raw.last().id
                val newItems = groupAlbums(raw, chatId).filter { it.matches(currentFilter) }
                Log.i(
                    TAG,
                    "loadMore: got ${newItems.size} items from ${resp.messages.size} messages" +
                        " (+${raw.size - resp.messages.size} album members appended)",
                )
                val seen = _items.value.map { it.messageId }.toHashSet()
                val added = newItems.filter { it.messageId !in seen }
                if (added.isNotEmpty()) {
                    _items.value = _items.value + added
                    knownMessageIds.addAll(newItems.map { it.messageId })
                }
                if (resp.messages.isEmpty()) {
                    _exhausted.value = true
                    break
                }
                if (shouldStopPaging(added = added.size, extraPages = extraPages)) break
                extraPages++
            }
            Log.i(
                TAG,
                "loadMore: done items=${_items.value.size} cursor=$oldestFetchedMessageId exhausted=${_exhausted.value}",
            )
        } finally {
            _loadingMore.value = false
        }
    }

    fun close() {
        val chatId = _currentChatId.value ?: return
        client.send(TdApi.CloseChat(chatId))
        _currentChatId.value = null
        _items.value = emptyList()
        knownMessageIds.clear()
        oldestFetchedMessageId = 0L
        currentFilter = MediaFilter.All
        _loaded.value = false
        _error.value = null
    }

    private fun parseMessage(message: TdApi.Message, chatId: Long): MediaItem? {
        return when (val c = message.content) {
            is TdApi.MessagePhoto -> {
                val photo = c.photo
                val largest = pickLargest(photo.sizes) ?: return null
                MediaItem(
                    messageId = message.id,
                    type = MediaType.Photo,
                    fileId = largest.photo.id,
                    thumbnailFileId = pickThumbnail(photo.sizes)?.photo?.id,
                    minithumbnail = photo.minithumbnail?.data,
                    width = largest.width,
                    height = largest.height,
                    fileSize = largest.photo.size,
                    mimeType = "image/jpeg",
                    caption = c.caption.text,
                    date = message.date,
                    chatId = chatId,
                    senderId = when (val sd = message.senderId) {
                        is TdApi.MessageSenderUser -> sd.userId
                        is TdApi.MessageSenderChat -> sd.chatId
                        else -> 0L
                    },
                    senderIsChat = message.senderId is TdApi.MessageSenderChat,
                )
            }
            is TdApi.MessageVideo -> {
                val video = c.video
                val thumbFile = video.thumbnail?.file
                MediaItem(
                    messageId = message.id,
                    type = MediaType.Video,
                    fileId = video.video.id,
                    thumbnailFileId = thumbFile?.id,
                    minithumbnail = video.minithumbnail?.data,
                    width = video.width,
                    height = video.height,
                    caption = c.caption.text,
                    date = message.date,
                    chatId = chatId,
                    senderId = when (val sd = message.senderId) {
                        is TdApi.MessageSenderUser -> sd.userId
                        is TdApi.MessageSenderChat -> sd.chatId
                        else -> 0L
                    },
                    senderIsChat = message.senderId is TdApi.MessageSenderChat,
                    supportsStreaming = video.supportsStreaming,
                    duration = video.duration,
                    fileSize = video.video.size,
                    mimeType = video.mimeType.takeIf { it.isNotBlank() },
                )
            }
            is TdApi.MessageAnimation -> {
                val anim = c.animation
                val thumbFile = anim.thumbnail?.file
                MediaItem(
                    messageId = message.id,
                    type = MediaType.Animation,
                    fileId = anim.animation.id,
                    thumbnailFileId = thumbFile?.id,
                    minithumbnail = anim.minithumbnail?.data,
                    width = anim.width,
                    height = anim.height,
                    caption = c.caption.text,
                    date = message.date,
                    chatId = chatId,
                    senderId = when (val sd = message.senderId) {
                        is TdApi.MessageSenderUser -> sd.userId
                        is TdApi.MessageSenderChat -> sd.chatId
                        else -> 0L
                    },
                    senderIsChat = message.senderId is TdApi.MessageSenderChat,
                    duration = anim.duration,
                    mimeType = anim.mimeType.takeIf { it.isNotBlank() },
                )
            }
            is TdApi.MessageAudio -> audioMediaItem(
                messageId = message.id,
                chatId = chatId,
                date = message.date,
                senderId = when (val sd = message.senderId) {
                    is TdApi.MessageSenderUser -> sd.userId
                    is TdApi.MessageSenderChat -> sd.chatId
                    else -> 0L
                },
                senderIsChat = message.senderId is TdApi.MessageSenderChat,
                audio = c.audio,
                caption = c.caption.text,
            )
            is TdApi.MessageText -> {
                val body = c.text.text
                if (body.isBlank()) return null
                MediaItem(
                    messageId = message.id,
                    type = MediaType.Text,
                    fileId = 0,
                    caption = body,
                    date = message.date,
                    chatId = chatId,
                    senderId = when (val sd = message.senderId) {
                        is TdApi.MessageSenderUser -> sd.userId
                        is TdApi.MessageSenderChat -> sd.chatId
                        else -> 0L
                    },
                    senderIsChat = message.senderId is TdApi.MessageSenderChat,
                )
            }
            else -> null
        }
    }

    private suspend fun completeTrailingAlbum(chatId: Long, page: MutableList<TdApi.Message>) {
        val albumId = page.lastOrNull()?.mediaAlbumId ?: 0L
        if (albumId == 0L) return
        repeat(2) {
            val cursor = page.lastOrNull()?.id ?: return
            val extra = client.execute(
                TdApi.SearchChatMessages(
                    chatId, null, "", null, cursor, 0, 10,
                    TdApi.SearchMessagesFilterEmpty(),
                ),
                timeoutMs = 10_000L,
            ).valueOrNull<TdApi.FoundChatMessages>()?.messages ?: return
            if (extra.isEmpty()) return
            page += extra
            if (extra.last().mediaAlbumId != albumId) return
        }
    }

    private fun groupAlbums(messages: List<TdApi.Message>, chatId: Long): List<MediaItem> {
        val out = ArrayList<MediaItem>(messages.size)
        var i = 0
        while (i < messages.size) {
            val albumId = messages[i].mediaAlbumId
            if (albumId == 0L) {
                parseMessage(messages[i], chatId)?.let { out += it }
                i++
                continue
            }
            var j = i
            while (j < messages.size && messages[j].mediaAlbumId == albumId) j++
            val run = messages.subList(i, j)
            val members = run.mapNotNull { parseMessage(it, chatId) }
            members.firstOrNull()?.let {
                out += it.copy(
                    albumId = albumId,
                    albumSize = members.size,
                    albumMembers = albumMembersInDisplayOrder(members),
                )
            }
            i = j
        }
        return out
    }

    private fun pickLargest(sizes: Array<TdApi.PhotoSize>): TdApi.PhotoSize? =
        sizes.maxByOrNull { it.width * it.height }

    private fun pickThumbnail(sizes: Array<TdApi.PhotoSize>): TdApi.PhotoSize? {
        val usable = sizes.filter { it.photo.id != 0 }
        val index = pickThumbnailIndex(usable.map { it.width to it.height }) ?: return null
        return usable[index]
    }

    companion object {
        private const val TAG = "TdMediaRepo"
    }
    suspend fun senderInfo(item: MediaItem): SenderInfo? {
        if (item.senderId == 0L) return null
        return if (item.senderIsChat) {
            val chat = client.execute(TdApi.GetChat(item.senderId), timeoutMs = 5_000L)
                .valueOrNull<TdApi.Chat>() ?: return null
            SenderInfo(chat.title.takeIf { it.isNotBlank() }, chat.photo?.small?.id)
        } else {
            val user = client.execute(TdApi.GetUser(item.senderId), timeoutMs = 5_000L)
                .valueOrNull<TdApi.User>() ?: return null
            val name = listOfNotNull(
                user.firstName.takeIf { it.isNotBlank() },
                user.lastName.takeIf { it.isNotBlank() },
            ).joinToString(" ").takeIf { it.isNotBlank() }
            SenderInfo(name, user.profilePhoto?.small?.id)
        }
    }
}

internal fun audioMediaItem(
    messageId: Long,
    chatId: Long,
    date: Int,
    senderId: Long,
    senderIsChat: Boolean,
    audio: TdApi.Audio,
    caption: String,
): MediaItem = MediaItem(
    messageId = messageId,
    type = MediaType.Audio,
    fileId = audio.audio.id,
    caption = caption,
    date = date,
    chatId = chatId,
    senderId = senderId,
    senderIsChat = senderIsChat,
    duration = audio.duration,
    title = audio.title.takeIf { it.isNotBlank() },
    performer = audio.performer.takeIf { it.isNotBlank() },
    fileName = audio.fileName.takeIf { it.isNotBlank() },
    mimeType = audio.mimeType.takeIf { it.isNotBlank() },
    fileSize = audio.audio.size,
)

internal fun shouldStopPaging(added: Int, extraPages: Int, maxExtraPages: Int = 3): Boolean =
    added > 0 || extraPages >= maxExtraPages

internal fun albumMembersInDisplayOrder(members: List<MediaItem>): List<MediaItem> = members.reversed()
