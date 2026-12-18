package quay.player

import android.graphics.Matrix
import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val PREVIEW_CLIP_MS = 25_000L

private val PREVIEW_AUDIO_ATTRIBUTES = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
    .build()

@OptIn(UnstableApi::class)
@Composable
actual fun PreviewPlayerSurface(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val currentOnFirstFrame by rememberUpdatedState(onFirstFrame)
    val startMs = (startPositionSeconds * 1_000.0).toLong().coerceAtLeast(0L)

    val player = remember(streamUrl) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
            val item = MediaItem.Builder()
                .setUri(Uri.parse(streamUrl))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build()
            setMediaItem(item, startMs)
            prepare()
        }
    }

    LaunchedEffect(player, muted) {
        player.volume = if (muted) 0f else 1f
        // An audible preview takes audio focus, so it pauses other apps' media and stops when another app takes it.
        // A muted one leaves focus alone.
        val handleAudioFocus = !muted
        player.setAudioAttributes(PREVIEW_AUDIO_ATTRIBUTES, handleAudioFocus)
    }

    LaunchedEffect(player, active) {
        player.playWhenReady = active
        if (!active) return@LaunchedEffect
        while (isActive) {
            delay(1_000L)
            val duration = player.duration
            if (duration > 0L && player.currentPosition >= startMs + PREVIEW_CLIP_MS) {
                player.seekTo(startMs)
            }
        }
    }

    val textureView = remember(context) { TextureView(context) }

    DisposableEffect(player, textureView) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                currentOnFirstFrame()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                applyCenterCrop(textureView, videoSize.width, videoSize.height)
            }
        }
        val layoutListener = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val size = player.videoSize
            if (size.width > 0 && size.height > 0) {
                applyCenterCrop(textureView, size.width, size.height)
            }
        }
        textureView.addOnLayoutChangeListener(layoutListener)
        player.addListener(listener)
        player.setVideoTextureView(textureView)
        onDispose {
            textureView.removeOnLayoutChangeListener(layoutListener)
            player.removeListener(listener)
            player.clearVideoTextureView(textureView)
            player.release()
        }
    }

    AndroidView(
        factory = { textureView },
        modifier = modifier,
    )
}

private fun applyCenterCrop(view: TextureView, videoWidth: Int, videoHeight: Int) {
    val viewWidth = view.width.toFloat()
    val viewHeight = view.height.toFloat()
    if (viewWidth <= 0f || viewHeight <= 0f) return
    if (videoWidth <= 0 || videoHeight <= 0) return
    val viewRatio = viewWidth / viewHeight
    val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
    val scaleX: Float
    val scaleY: Float
    if (videoRatio > viewRatio) {
        scaleX = videoRatio / viewRatio
        scaleY = 1f
    } else {
        scaleX = 1f
        scaleY = viewRatio / videoRatio
    }
    val matrix = Matrix().apply {
        setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
    }
    view.setTransform(matrix)
}
