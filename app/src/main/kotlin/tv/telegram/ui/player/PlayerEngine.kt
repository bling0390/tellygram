package tv.telegram.ui.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import tv.telegram.td.TdDataSource
import tv.telegram.td.TdDataSourceFactory
import tv.telegram.td.TdFileRepository

internal sealed interface PlaybackTarget {
    data class Stream(val fileId: Int) : PlaybackTarget
    data class Local(val path: String) : PlaybackTarget
}

internal enum class EngineErrorKind {
    UnsupportedCodec,
    UnrecognisedStream,
    Other,
}

internal class PlayerEngine(
    context: Context,
    fileRepo: TdFileRepository,
    preferSoftwareVideo: Boolean = false,
) {
    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(
            NextRenderersFactory(context).apply {
                setEnableDecoderFallback(true)
                setExtensionRendererMode(
                    if (preferSoftwareVideo) {
                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    } else {
                        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    },
                )
            },
        )
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(context).setDataSourceFactory(
                TdDataSourceFactory(
                    fileRepo = fileRepo,
                    fallback = DefaultDataSource.Factory(context),
                ),
            ),
        )
        .build()
        .apply { playWhenReady = true }

    private var target: PlaybackTarget? = null

    fun load(target: PlaybackTarget, startMs: Long = 0L) {
        this.target = target
        player.setMediaItem(MediaItem.fromUri(uriOf(target)))
        player.prepare()
        if (startMs > 0L) player.seekTo(startMs)
    }

    fun reload(target: PlaybackTarget, startMs: Long = 0L) {
        player.stop()
        player.clearMediaItems()
        load(target, startMs)
    }

    fun replay(startMs: Long = 0L) {
        target?.let { reload(it, startMs) }
    }

    fun setSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
    }

    fun togglePlayPause() {
        if (player.isPlaying) player.pause() else player.play()
    }

    fun seekBy(deltaMs: Long) {
        val duration = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        player.seekTo((player.currentPosition + deltaMs).coerceIn(0L, duration))
    }

    fun classify(error: PlaybackException): EngineErrorKind = when {
        error.errorCodeName.startsWith("ERROR_CODE_DECODER") ||
            error.message?.contains("NO_EXCEEDS_CAPABILITIES") == true ->
            EngineErrorKind.UnsupportedCodec
        causes(error).any { it is UnrecognizedInputFormatException } ->
            EngineErrorKind.UnrecognisedStream
        else -> EngineErrorKind.Other
    }

    fun release() {
        player.release()
    }

    private fun causes(t: Throwable?): Sequence<Throwable> =
        generateSequence(t) { it.cause }

    private fun uriOf(target: PlaybackTarget): Uri = when (target) {
        is PlaybackTarget.Stream -> TdDataSource.uriFor(target.fileId)
        is PlaybackTarget.Local -> Uri.parse("file://${target.path}")
    }
}
