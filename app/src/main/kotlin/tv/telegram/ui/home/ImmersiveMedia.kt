package tv.telegram.ui.home

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import java.io.File
import kotlinx.coroutines.delay
import tv.telegram.R
import tv.telegram.td.FileDownloadState
import tv.telegram.td.MediaItem

/**
 * One immersive page: the media fills the 544x412 surface. Only video, photo and
 * album cards are passed here by the home feed.
 */
@Composable
internal fun ImmersiveMediaPage(
    item: MediaItem,
    state: HomeState,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    val kind = remember(item.messageId, item.type, item.albumSize) { item.cellKind() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .focusStroke(
                draw = true,
                width = HomeSpec.FocusBorder,
                color = if (focused) HomeSpec.White else HomeSpec.Background,
                corner = HomeSpec.Corner,
            )
            .clip(RoundedCornerShape(HomeSpec.Corner))
            .background(HomeSpec.SurfaceContainer, RoundedCornerShape(HomeSpec.Corner)),
    ) {
        when (kind) {
            is MediaCellKind.Album -> MediaCardContent(item = item, state = state)
            is MediaCellKind.Photo, is MediaCellKind.Video -> {
                ImmersiveThumbnail(
                    item = item,
                    state = state,
                    isVideo = kind is MediaCellKind.Video,
                )
                ImmersiveCaptionOverlay(item = item, isVideo = kind is MediaCellKind.Video)
            }
            else -> Unit
        }
    }
}

@Composable
private fun BoxScope.ImmersiveThumbnail(
    item: MediaItem,
    state: HomeState,
    isVideo: Boolean,
) {
    val fileStates by state.fileStates.collectAsStateWithLifecycle()
    val thumbFileId = (item.thumbnailFileId ?: item.fileId).takeIf { it != 0 }
    val fileState = thumbFileId?.let { fileStates[it] } as? FileDownloadState.Local
    val localPath = fileState?.path ?: item.thumbnailLocalPath ?: item.localPath

    var imageFailed by remember(item.messageId, localPath) { mutableStateOf(false) }
    var waitOver by remember(item.messageId) { mutableStateOf(false) }
    val spinner = rememberInfiniteTransition(label = "immersive-thumb-spinner")
    val spinnerAngle by spinner.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "immersive-thumb-spinner-angle",
    )

    LaunchedEffect(thumbFileId) {
        if (thumbFileId != null && localPath == null) {
            state.ensureMediaFile(thumbFileId, priority = 24)
        }
    }
    LaunchedEffect(item.messageId) {
        waitOver = false
        delay(ThumbnailTimeoutMs)
        waitOver = true
    }

    val showImage = localPath != null && !imageFailed
    val showGlyph = !showImage && (imageFailed || waitOver || thumbFileId == null)
    val showLoading = !showImage && !showGlyph

    if (showImage) {
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current)
                .data(File(localPath!!))
                .crossfade(true)
                .build(),
            contentDescription = item.caption,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
            onError = { imageFailed = true },
        )
    } else if (showLoading) {
        Icon(
            painter = painterResource(R.drawable.ic_progress_activity),
            contentDescription = null,
            tint = HomeSpec.OnSurface,
            modifier = Modifier
                .align(Alignment.Center)
                .size(40.dp)
                .rotate(spinnerAngle),
        )
    } else if (showGlyph) {
        Icon(
            imageVector = if (isVideo) Icons.Outlined.VideoFile else Icons.Outlined.Image,
            contentDescription = null,
            tint = HomeSpec.OnSurface,
            modifier = Modifier
                .align(Alignment.Center)
                .size(64.dp),
        )
    }

    if (isVideo && showImage) {
        Icon(
            imageVector = Icons.Outlined.PlayCircle,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier
                .align(Alignment.Center)
                .size(72.dp),
        )
    }
}

/**
 * The 544x124 caption plate from the wide frames:
 * 16dp inset, 12dp caption/meta gap, 14sp/20sp Inter text.
 */
@Composable
private fun BoxScope.ImmersiveCaptionOverlay(
    item: MediaItem,
    isVideo: Boolean,
) {
    val caption = item.caption?.takeIf { it.isNotBlank() }
    val parts = item.immersiveMetaParts()
    if (caption == null && parts.isEmpty()) return

    val durationText = if (isVideo && item.duration > 0) formatDuration(item.duration) else null
    val tailParts = if (durationText != null) parts.drop(1) else parts

    Box(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(124.dp)
            .testTag("home-immersive-caption")
            .shadow(
                elevation = 10.dp,
                shape = RoundedCornerShape(HomeSpec.Corner),
                clip = false,
                ambientColor = Color(0x4D1E2023),
                spotColor = Color(0x4D1E2023),
            )
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color(0xFF1E2023)),
                ),
            )
            .padding(16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (caption != null) {
                Text(
                    text = caption,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (parts.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home-immersive-meta"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val metaStyle = MaterialTheme.typography.labelLarge.copy(color = Color.White)
                    if (durationText != null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Schedule,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(text = durationText, style = metaStyle)
                        }
                    }
                    tailParts.forEachIndexed { index, part ->
                        if (durationText != null || index > 0) {
                            Text(text = "/", style = metaStyle)
                        }
                        Text(text = part, style = metaStyle)
                    }
                }
            }
        }
    }
}
