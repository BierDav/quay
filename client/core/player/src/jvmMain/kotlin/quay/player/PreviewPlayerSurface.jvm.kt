package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.rememberVideoPlayerState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.awt.GraphicsEnvironment
import dev.nucleusframework.mediaplayer.VideoPlayerSurface as NucleusVideoPlayerSurface

private const val PREVIEW_CLIP_SECONDS = 25.0

@Composable
actual fun PreviewPlayerSurface(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier,
) {
    if (GraphicsEnvironment.isHeadless()) return

    val currentOnFirstFrame by rememberUpdatedState(onFirstFrame)
    val state = rememberVideoPlayerState()

    LaunchedEffect(streamUrl) {
        state.loop = true
        state.volume = if (muted) 0f else 1f
        state.openUri(streamUrl, if (active) InitialPlayerState.PLAY else InitialPlayerState.PAUSE)
    }

    LaunchedEffect(muted) {
        state.volume = if (muted) 0f else 1f
    }

    LaunchedEffect(active) {
        if (active) state.play() else state.pause()
    }

    LaunchedEffect(streamUrl, active) {
        if (active) {
            monitorPreviewPlayback(state, startPositionSeconds) { currentOnFirstFrame() }
        }
    }

    NucleusVideoPlayerSurface(
        playerState = state,
        modifier = modifier,
        contentScale = ContentScale.Crop,
    )
}

private suspend fun monitorPreviewPlayback(
    state: VideoPlayerState,
    startPositionSeconds: Double,
    onFirstFrame: () -> Unit,
) {
    val startMs = (startPositionSeconds * 1_000.0).toLong().coerceAtLeast(0L)
    var sought = false
    var reportedFrame = false
    while (currentCoroutineContext().isActive) {
        if (!sought && state.duration > 0.0) {
            if (startMs > 0L && startPositionSeconds < state.duration - 10.0) {
                state.playback.seekToMillis(startMs)
            }
            sought = true
        }
        if (!reportedFrame && state.isPlaying && state.playback.videoWidth > 0) {
            reportedFrame = true
            onFirstFrame()
        }
        if (sought && state.currentTime >= startPositionSeconds + PREVIEW_CLIP_SECONDS) {
            state.playback.seekToMillis(startMs)
        }
        delay(500L)
    }
}
