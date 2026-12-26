package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.rememberVideoPlayerState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

private const val PREVIEW_CLIP_SECONDS = 25.0

/** Desktop and Samsung TV use the same Nucleus player. Only the surface it draws on differs. */
@Composable
internal fun rememberPreviewPlayer(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
): VideoPlayerState = key(streamUrl, startPositionSeconds) {
    val player = rememberVideoPlayerState()
    val firstFrame by rememberUpdatedState(onFirstFrame)
    val playing by rememberUpdatedState(active)
    LaunchedEffect(muted) { player.volume = if (muted) 0f else 1f }
    LaunchedEffect(player) {
        player.loop = true
        // Opening paused keeps an audible preview from playing the beginning of the film before the seek.
        player.openUri(streamUrl, InitialPlayerState.PAUSE)
        snapshotFlow { player.hasMedia || player.error != null }.first { it }
        if (player.error != null) return@LaunchedEffect
        val start = startPositionSeconds.takeIf { it > 0 && it < player.duration - 10.0 } ?: 0.0
        val startMs = (start * 1_000.0).toLong()
        if (startMs > 0) player.playback.seekToMillis(startMs)
        if (playing) player.play()
        player.loopPreview(startMs) { firstFrame() }
    }
    LaunchedEffect(active) {
        if (player.hasMedia) {
            if (active) player.play() else player.pause()
        }
    }
    player
}

private suspend fun VideoPlayerState.loopPreview(startMs: Long, onFirstFrame: () -> Unit) {
    val endSeconds = startMs / 1_000.0 + PREVIEW_CLIP_SECONDS
    snapshotFlow { error != null || (isPlaying && !isLoading && playback.videoWidth > 0) }.first { it }
    if (error != null) return
    onFirstFrame()
    while (currentCoroutineContext().isActive && error == null) {
        if (isPlaying && currentTime >= endSeconds) playback.seekToMillis(startMs)
        delay(500L)
    }
}
