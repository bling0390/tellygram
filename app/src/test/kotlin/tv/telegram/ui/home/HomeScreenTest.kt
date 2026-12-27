@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package tv.telegram.ui.home

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.telegram.td.ChatItem
import tv.telegram.td.ChatType
import tv.telegram.td.FileDownloadState
import tv.telegram.td.MediaFilter
import tv.telegram.td.MediaItem
import tv.telegram.td.MediaType
import tv.telegram.ui.focus.BackController
import tv.telegram.ui.focus.LocalBackController
import tv.telegram.ui.BrowseMode
import tv.telegram.td.SenderInfo

/** Stand-in for MainViewModel: the real one starts TDLib, which cannot run on the JVM. */
internal class FakeHomeState(
    media: List<MediaItem> = defaultMedia,
    archive: List<ChatItem> = emptyList(),
) : HomeState {
    override val chatList: StateFlow<List<ChatItem>> = MutableStateFlow(

        listOf(chat(1, "Alpha"), chat(2, "Beta")),
    )
    override val archiveChats: StateFlow<List<ChatItem>> = MutableStateFlow(archive)
    override val mediaItems: StateFlow<List<MediaItem>> = MutableStateFlow(media)
    override val currentChatId = MutableStateFlow<Long?>(null)
    override val mediaLoadingMore: StateFlow<Boolean> = MutableStateFlow(false)
    override val mediaExhausted: StateFlow<Boolean> = MutableStateFlow(false)
    override val fileStates: StateFlow<Map<Int, FileDownloadState>> = MutableStateFlow(emptyMap())
    val browseModeFlow = MutableStateFlow(BrowseMode.Normal)
    override val browseMode: StateFlow<BrowseMode> get() = browseModeFlow

    /** What the UI asked for, so the click tests can assert it. */
    private val returnFocus = MutableStateFlow<Long?>(null)
    var consumeReturnFocusCount = 0

    override val playerReturnFocusMessageId: StateFlow<Long?> get() = returnFocus

    override fun setPlayerReturnFocus(messageId: Long) { returnFocus.value = messageId }
    override fun consumePlayerReturnFocus() {
        consumeReturnFocusCount++
        returnFocus.value = null
    }

    /** Test hook: pretend a viewer closed and asked for this card back. */
    fun requestReturnFocus(messageId: Long) { returnFocus.value = messageId }

    var openedChatId: Long? = null
    /** How many times the UI asked for a chat to be loaded, so a re-query is visible. */
    var openCount = 0
    var filterSet: MediaFilter? = null
    var loadedMore = false

    override fun ensureMediaFile(fileId: Int, priority: Int) = Unit
    override fun openChat(chatId: Long) { openedChatId = chatId; currentChatId.value = chatId; openCount++ }

    var pinnedTo: Pair<Long, Boolean>? = null
    var mutedTo: Pair<Long, Boolean>? = null
    var archivedTo: Pair<Long, Boolean>? = null

    override fun toggleChatPin(chatId: Long, inArchive: Boolean, pinned: Boolean) {
        pinnedTo = chatId to pinned
    }

    override fun toggleChatMute(chatId: Long, muted: Boolean) { mutedTo = chatId to muted }
    override fun toggleChatArchive(chatId: Long, archived: Boolean) { archivedTo = chatId to archived }

    /** Last destructive action the UI asked for, with the revoke the rules produced. */
    var deletedWithRevoke: Pair<Long, Boolean>? = null
    /** What isGroupOwner should answer (the real one asks TDLib). */
    var ownerAnswer = false

    override fun deleteChat(chat: ChatItem, revoke: Boolean) { deletedWithRevoke = chat.id to revoke }

    /** What the popup handed the viewer, so a test can assert the walk list. */
    var viewerHandover: Pair<Int, Long>? = null

    override fun openViewerByMessage(items: List<MediaItem>, messageId: Long) {
        viewerHandover = items.size to messageId
    }
    /** What the text popup resolves as the sender; null keeps the fallback label. */
    var senderInfo: SenderInfo? = null

    override suspend fun senderInfoFor(item: MediaItem): SenderInfo? = senderInfo

    override suspend fun isGroupOwner(chatId: Long): Boolean = ownerAnswer
    override fun loadMoreMedia() { loadedMore = true }
    override fun setMediaFilter(filter: MediaFilter) { filterSet = filter }

    private companion object {
        /** Index 2 is a video, so the confirm tests can tell the two destinations apart. */
        val defaultMedia = listOf(media(1), media(2), video(3), media(4), media(5))

        fun chat(id: Long, title: String) = ChatItem(
            id = id,
            title = title,
            type = ChatType.Private,
            unreadCount = 0,
            lastMessageText = null,
        )

        fun media(id: Long) = MediaItem(messageId = id, type = MediaType.Photo, fileId = 0)
        fun video(id: Long) = MediaItem(messageId = id, type = MediaType.Video, fileId = 0)
    }
}

/**
 * The home screen's D-pad graph end to end: focus moves through real key presses and
 * the Back rules are dispatched through the project's BackController.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class HomeScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val back = BackController()
    private val state = FakeHomeState()
    /** Stands in for the shell's top-bar Down target. */
    private val contentEntry = FocusRequester()

    private companion object {
        const val TOP_BAR_TAG = "test-top-bar"
    }

    /** Renders HomeScreen under a stand-in top bar that owns the Back target. */
    private fun show(
        withTopBar: Boolean = true,
        onOpenPlayer: (Int) -> Unit = { },
        onOpenPhoto: (Int) -> Unit = { },
        onOpenMediaItem: (MediaItem) -> Unit = { },
        // Override to drive the page with different data (e.g. a chat that has no media).
        withState: HomeState = state,
    ) {
        val topBar = FocusRequester()
        rule.setContent {
            CompositionLocalProvider(LocalBackController provides back) {
                Column {
                    if (withTopBar) {
                        Box(
                            Modifier
                                .size(40.dp)
                                .testTag(TOP_BAR_TAG)
                                .focusRequester(topBar)
                                .focusable(),
                        )
                    }
                    HomeScreen(
                        state = withState,
                        onOpenPlayer = onOpenPlayer,
                        onOpenPhoto = onOpenPhoto,
                        onOpenMediaItem = onOpenMediaItem,
                        contentEntryFocus = contentEntry,
                        topBarFocus = if (withTopBar) topBar else null,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    // ── 会话列表 → 媒体格 ─────────────────────────────────────────────────────

    @Test
    fun `OK on a chat row enters the media grid`() {
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        // OK is the "go into the pane" key now: it lands on the pane's first card (2026-10-15).
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").assertIsFocused()
    }

    @Test
    fun `immersive mode hides chips and renders only videos split out of albums`() {
        val album = MediaItem(
            messageId = 20,
            type = MediaType.Photo,
            fileId = 0,
            albumSize = 4,
            albumMembers = listOf(
                MediaItem(messageId = 21, type = MediaType.Photo, fileId = 0, caption = "album caption"),
                MediaItem(messageId = 22, type = MediaType.Video, fileId = 0, caption = "own caption"),
                MediaItem(messageId = 23, type = MediaType.Animation, fileId = 0),
                MediaItem(messageId = 24, type = MediaType.Video, fileId = 0),
            ),
        )
        val st = FakeHomeState(
            media = listOf(
                MediaItem(messageId = 11, type = MediaType.Photo, fileId = 0, caption = "immersive photo"),
                MediaItem(messageId = 12, type = MediaType.Audio, fileId = 0, title = "hidden audio"),
                MediaItem(messageId = 13, type = MediaType.Video, fileId = 0, caption = "standalone video"),
                MediaItem(messageId = 14, type = MediaType.Animation, fileId = 0, caption = "hidden animation"),
                MediaItem(messageId = 15, type = MediaType.Text, fileId = 0, caption = "hidden text"),
                album,
            ),
        )
        show(withState = st)
        rule.runOnIdle { st.browseModeFlow.value = BrowseMode.Immersive }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-immersive-pager").assertIsFocused()

        rule.onNodeWithText("ALL").assertDoesNotExist()
        rule.onNodeWithTag("home-immersive-pager").assertExists()
        rule.onNodeWithText("standalone video").assertExists()
        rule.onNodeWithText("immersive photo").assertDoesNotExist()
        rule.onNodeWithText("hidden animation").assertDoesNotExist()
        rule.onNodeWithText("hidden audio").assertDoesNotExist()
        rule.onNodeWithText("hidden text").assertDoesNotExist()
        rule.onNodeWithTag("home-immersive-pager").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1 / 3"),
        )

        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
        rule.onNodeWithTag("home-immersive-pager").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2 / 3"),
        )
        assertTrue(
            rule.onAllNodesWithText("album caption").fetchSemanticsNodes().isNotEmpty(),
        )

        rule.runOnIdle { st.browseModeFlow.value = BrowseMode.Normal }
        rule.waitForIdle()
        rule.onNodeWithText("ALL").assertExists()
        rule.onNodeWithTag("home-immersive-pager").assertDoesNotExist()
    }

    @Test
    fun `immersive pages move one at a time and Left returns to the chat`() {
        val st = FakeHomeState(
            media = listOf(21L, 22L, 23L).map {
                MediaItem(messageId = it, type = MediaType.Video, fileId = 0)
            },
        )
        show(withState = st)
        rule.runOnIdle { st.browseModeFlow.value = BrowseMode.Immersive }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-immersive-pager").assertIsFocused()

        fun pageIs(description: String) {
            rule.onNodeWithTag("home-immersive-pager").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description),
            )
        }

        pageIs("1 / 3")
        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionUp) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        pageIs("1 / 3")

        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        pageIs("2 / 3")
        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        pageIs("3 / 3")
        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionUp) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        pageIs("2 / 3")

        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-immersive-pager").assertIsFocused()
        pageIs("2 / 3")

        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").assertIsFocused()
    }

    @Test
    fun `immersive Center opens the media on the current page`() {
        val st = FakeHomeState(
            media = listOf(
                MediaItem(messageId = 30, type = MediaType.Video, fileId = 0),
                MediaItem(
                    messageId = 20,
                    type = MediaType.Photo,
                    fileId = 0,
                    albumSize = 3,
                    albumMembers = listOf(
                        MediaItem(messageId = 21, type = MediaType.Video, fileId = 0),
                        MediaItem(messageId = 22, type = MediaType.Video, fileId = 0),
                        MediaItem(messageId = 23, type = MediaType.Photo, fileId = 0),
                    ),
                ),
            ),
        )
        var photo = -1
        var player = -1
        val opened = mutableListOf<Long>()
        show(
            withState = st,
            onOpenPlayer = { player = it },
            onOpenPhoto = { photo = it },
            onOpenMediaItem = { opened += it.messageId },
        )
        rule.runOnIdle { st.browseModeFlow.value = BrowseMode.Immersive }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)
        rule.waitForIdle()
        rule.onNodeWithTag("home-immersive-pager").assertIsFocused()
        rule.onNodeWithTag("home-immersive-pager").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1 / 3"),
        )
        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(listOf(30L), opened)
        assertEquals(3 to 30L, st.viewerHandover)
        assertEquals(-1, photo)
        assertEquals(-1, player)

        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
        rule.onNodeWithTag("home-immersive-pager").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2 / 3"),
        )
        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(listOf(30L, 21L), opened)
        assertEquals(3 to 21L, st.viewerHandover)

        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("home-immersive-pager").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(listOf(30L, 21L, 22L), opened)
        assertEquals(3 to 22L, st.viewerHandover)
    }

    // ── 媒体格的四向边界 ──────────────────────────────────────────────────────

    @Test
    fun `left from the first column returns to the selected chat`() {
        show()
        rule.onNodeWithTag("home-media-cell-0").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").assertIsFocused()
    }

    @Test
    fun `left from the wall reaches the archived chat, not the Back row`() {
        // The archived list's item 0 is the Back row. Left from the wall must go to the chat the
        // wall belongs to, not to whatever the geometric search meets first (2026-10-17).
        show(
            withState = FakeHomeState(
                archive = listOf(
                    ChatItem(
                        id = 3L,
                        title = "Archived A",
                        type = ChatType.Private,
                        unreadCount = 0,
                        lastMessageText = null,
                    ),
                ),
            ),
        )
        rule.onNodeWithTag("home-archived-row").requestFocus()
        rule.waitForIdle()
        // The row has to hold focus for its Center to toggle, and swapping lists a few times is
        // the part that used to leave the entry flag stale.
        repeat(3) {
            rule.onNodeWithTag("home-archived-row").performKeyInput { pressKey(Key.DirectionCenter) }
            rule.waitForIdle()
        }
        rule.onNodeWithTag("home-chat-row-3").requestFocus()
        rule.waitForIdle()

        rule.onNodeWithTag("home-chat-row-3").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").assertIsFocused()

        rule.onNodeWithTag("home-media-cell-0").performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()

        rule.onNodeWithTag("home-chat-row-3").assertIsFocused()
    }

    @Test
    fun `right at the last column stops there`() {
        show()
        rule.onNodeWithTag("home-media-cell-2").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-2").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-2").assertIsFocused()
    }

    @Test
    // Robolectric does not reliably apply *programmatic* focus requests here: key-driven
    // moves assert fine, but a requestFocus() issued from Back dispatch or from a
    // focusProperties edge does not land before the assertion. The RULES behind these
    // cases are covered by HomeRulesTest#backTarget / rememberedIndexFor; the moves
    // themselves need a device or emulator run.
    @org.junit.Ignore("needs device: Robolectric does not settle programmatic focus")
    fun `up from the first row reaches the active chip and remembers the cell`() {
        show()
        rule.onNodeWithTag("home-media-cell-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-1").performKeyInput { pressKey(Key.DirectionUp) }
        rule.waitForIdle()
        // The active chip is ALL; its parent is the focusable chip container.
        rule.onNodeWithText("ALL").onParent().assertIsFocused()

        // Down returns to the remembered cell rather than to [0,0].
        rule.onNodeWithText("ALL").onParent().performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-1").assertIsFocused()
    }

    // ── 后退键 ────────────────────────────────────────────────────────────────

    @Test
    // Robolectric does not reliably apply *programmatic* focus requests here: key-driven
    // moves assert fine, but a requestFocus() issued from Back dispatch or from a
    // focusProperties edge does not land before the assertion. The RULES behind these
    // cases are covered by HomeRulesTest#backTarget / rememberedIndexFor; the moves
    // themselves need a device or emulator run.
    @org.junit.Ignore("needs device: Robolectric does not settle programmatic focus")
    fun `back from cell zero returns to the selected chat`() {
        show()
        rule.onNodeWithTag("home-media-cell-0").requestFocus()
        rule.waitForIdle()
        rule.runOnIdle { back.dispatch() }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").assertIsFocused()
    }

    @Test
    // Robolectric does not reliably apply *programmatic* focus requests here: key-driven
    // moves assert fine, but a requestFocus() issued from Back dispatch or from a
    // focusProperties edge does not land before the assertion. The RULES behind these
    // cases are covered by HomeRulesTest#backTarget / rememberedIndexFor; the moves
    // themselves need a device or emulator run.
    @org.junit.Ignore("needs device: Robolectric does not settle programmatic focus")
    fun `back from a deeper cell goes to cell zero`() {
        show()
        rule.onNodeWithTag("home-media-cell-3").requestFocus()
        rule.waitForIdle()
        rule.runOnIdle { back.dispatch() }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").assertIsFocused()
    }

    @Test
    // Robolectric does not reliably apply *programmatic* focus requests here: key-driven
    // moves assert fine, but a requestFocus() issued from Back dispatch or from a
    // focusProperties edge does not land before the assertion. The RULES behind these
    // cases are covered by HomeRulesTest#backTarget / rememberedIndexFor; the moves
    // themselves need a device or emulator run.
    @org.junit.Ignore("needs device: Robolectric does not settle programmatic focus")
    fun `back from the chips returns to the selected chat`() {
        show()
        rule.onNodeWithText("Video").onParent().requestFocus()
        rule.waitForIdle()
        rule.runOnIdle { back.dispatch() }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").assertIsFocused()
    }

    @Test
    // Robolectric does not reliably apply *programmatic* focus requests here: key-driven
    // moves assert fine, but a requestFocus() issued from Back dispatch or from a
    // focusProperties edge does not land before the assertion. The RULES behind these
    // cases are covered by HomeRulesTest#backTarget / rememberedIndexFor; the moves
    // themselves need a device or emulator run.
    @org.junit.Ignore("needs device: Robolectric does not settle programmatic focus")
    fun `back from the chat list returns to the top bar`() {
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.runOnIdle { back.dispatch() }
        rule.waitForIdle()
        rule.onNodeWithTag(TOP_BAR_TAG).assertIsFocused()
    }
    // ── OK / Enter must actually do something ─────────────────────────────────

    @Test
    fun `OK on a chat row does not query it`() {
        // The row was selected when it took focus and that load is on its way; OK is the
        // "go into the pane" key, not a second query (2026-10-15).
        show()
        rule.onNodeWithTag("home-chat-row-2").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()
        assertEquals(1, state.openCount)

        rule.onNodeWithTag("home-chat-row-2").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        assertEquals(1, state.openCount)
    }

    @Test
    fun `focus returning to the chat already on screen does not reload it`() {
        // The repository already shows this chat's media, so focus coming back to its row (Left
        // from the grid, or after a viewer) must not re-query from page one (2026-10-17).
        state.currentChatId.value = 1L

        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        assertEquals(0, state.openCount)
    }

    @Test
    fun `OK on a photo card opens the photo preview`() {
        var previewed = -1
        var played = -1
        show(onOpenPlayer = { played = it }, onOpenPhoto = { previewed = it })
        rule.onNodeWithTag("home-media-cell-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-1").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(1, previewed)
        assertEquals(-1, played)
    }

    @Test
    fun `OK on a video card opens the player`() {
        var previewed = -1
        var played = -1
        show(onOpenPlayer = { played = it }, onOpenPhoto = { previewed = it })
        rule.onNodeWithTag("home-media-cell-2").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-2").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(2, played)
        assertEquals(-1, previewed)
    }

    // ── returning from a full-screen viewer ────────────────────────────────────

    @Test
    fun `a return hint is consumed and cleared after a viewer closes`() {
        show()
        state.requestReturnFocus(4L)
        rule.waitForIdle()
        assertEquals(1, state.consumeReturnFocusCount)
    }

    @Test
    fun `a return hint puts focus back on the card`() {
        show()
        // Start on the chat list, the way a page that was re-composed after a viewer does.
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()

        state.requestReturnFocus(4L)
        rule.waitForIdle()

        // media(4) is the fourth card; the hint must turn into focus on it, not just be eaten.
        rule.onNodeWithTag("home-media-cell-3").assertIsFocused()
        assertEquals(1, state.consumeReturnFocusCount)
    }

    @Test
    fun `an unknown return hint is left alone`() {
        show()
        state.requestReturnFocus(999L)
        rule.waitForIdle()
        assertEquals(0, state.consumeReturnFocusCount)
    }


    @Test
    fun `the archived row toggles the list and becomes Back`() {
        // The 2026-09-26 frames: confirming the Archived Chats row swaps in the archived
        // list AND the row turns into "Back"; confirming that returns to the normal list.
        show()
        rule.onNodeWithTag("home-archived-row").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithText("Archived Chats").assertExists()

        rule.onNodeWithTag("home-archived-row").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-archived-row").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithText("Back").assertExists()

        rule.onNodeWithTag("home-archived-row").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithText("Archived Chats").assertExists()
    }

    @Test
    fun `down from the top bar lands on the archived row`() {
        // Product decision (2026-09-26): the list's first focusable is the Archived Chats
        // row, so the shell's entry requester is attached there — not to the selected chat.
        show()
        rule.runOnIdle { runCatching { contentEntry.requestFocus() } }
        rule.waitForIdle()
        rule.onNodeWithTag("home-archived-row").assertIsFocused()
    }

@Test
    fun `the filter row is drawn as soon as a chat holds focus`() {
        // The pane has no subject until a chat is selected, and focus IS the selection
        // (2026-10-15): landing on a row is enough — it no longer takes an OK press.
        show()
        rule.onNodeWithText("ALL").assertDoesNotExist()

        rule.onNodeWithTag("home-chat-row-2").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithText("ALL").assertExists()
    }

    @Test
    fun `up from the first chat lands on the archived row`() {
        // The list reads as one column: the archived row sits above the first chat, and the
        // top bar is only reached from that row. It used to jump straight to the bar.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionUp) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-archived-row").assertIsFocused()
    }

    @Test
    fun `right from the chat list reaches the pane as soon as a chat holds focus`() {
        // Focus IS the selection (2026-10-15), so landing on a row already makes it the
        // pane's subject: Right moves into the grid with no OK press.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").assertIsFocused()
    }

    @Test
    fun `right stays put when the pane has no cells`() {
        // The guard that has to survive the change: with nothing loaded on the right there
        // is no cell to move into, so Right must stay put instead of aiming at a requester
        // that is not attached (the focus search throws on those).
        show(withState = FakeHomeState(media = emptyList()))
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").assertIsFocused()
    }

    // ── 焦点去抖（2026-10-15）─────────────────────────────────────────────────

    @Test
    fun `focusing a chat does not fire the query until focus settles`() {
        // Focus selects for the eye at once, but the query waits: holding Down through a
        // long list must not fire one TDLib query per row it passes.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        assertNull(state.openedChatId)
    }

    @Test
    fun `the chat opens once focus has settled`() {
        show()
        rule.onNodeWithTag("home-chat-row-2").requestFocus()
        rule.waitForIdle()

        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        assertEquals(2L, state.openedChatId)
    }

    @Test
    fun `only the chat focus lands on is opened`() {
        // The pending open is cancelled when focus moves on, so passing through a row does
        // not query it.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(100)

        rule.onNodeWithTag("home-chat-row-2").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        assertEquals(2L, state.openedChatId)
    }

    @Test
    fun `OK leaves the pending load alone and enters the pane`() {
        // OK used to cancel the settle timer and query at once. It no longer queries, so the
        // load the focus started has to still arrive — otherwise the pane stays empty.
        show()
        rule.onNodeWithTag("home-chat-row-2").requestFocus()
        rule.waitForIdle()
        assertNull(state.openedChatId)

        rule.onNodeWithTag("home-chat-row-2").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").assertIsFocused()
        assertNull(state.openedChatId)

        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        assertEquals(2L, state.openedChatId)
        assertEquals(1, state.openCount)
    }

    @Test
    fun `focus coming back to the same chat does not query it again`() {
        // Left from the grid lands on the row it left. openAndLoad blanks the pane, resets the
        // pagination cursor and drops the chosen filter, so coming back must not run it.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()
        assertEquals(1, state.openCount)

        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").assertIsFocused()

        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()
        assertEquals(1, state.openCount)
    }

    @Test
    fun `going to another chat and back queries it again`() {
        // The guard is about the chat on screen, not about querying once and never again.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        rule.onNodeWithTag("home-chat-row-2").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(ChatOpenDebounceMs + 50)
        rule.waitForIdle()

        assertEquals(3, state.openCount)
        assertEquals(1L, state.openedChatId)
    }

    @Test
    fun `reproduces the card-to-list-then-right crash`() {
        // Reported on device: focus a media card, come back to the chat list, press Down
        // then Right -> crash. Walk exactly that path; the harness will show the exception.
        show()
        rule.onNodeWithTag("home-chat-row-1").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-media-cell-0").assertIsFocused()

        // Back to the chat list (the BackController path), then Down + Right again.
        rule.runOnIdle { back.dispatch() }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-1").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.onNodeWithTag("home-chat-row-2").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
    }

    @Test
    fun `the page backdrop matches the window backdrop`() {
        // Both shell pages now paint an opaque root, because the NavHost can keep the outgoing
        // page composed while a tab switch settles. The window paints one too (themes.xml), and
        // colors.xml says it is kept in sync so the sliver behind Compose — cold start, a
        // transition — matches the pages. Drift between the two would show up as a seam.
        val window = ContextCompat.getColor(
            RuntimeEnvironment.getApplication(),
            tv.telegram.R.color.window_background,
        )
        assertEquals(window, HomeSpec.Background.toArgb())
    }
}
