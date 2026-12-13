package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow
import quay.data.model.VideoId

data class PlayerState(
    val videoId: VideoId? = null,
    val isPlaying: Boolean = false,
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val isBuffering: Boolean = false,
)

/**
 * Cross-platform playback abstraction: Media3 ExoPlayer on Android (phone & TV)
 * and AVPlayer via Nucleus media-player on macOS.
 */
interface PlayerController {
    val state: StateFlow<PlayerState>
    fun load(videoId: VideoId, streamUrl: String, startPositionSeconds: Double = 0.0)
    fun play()
    fun pause()
    fun seekTo(positionSeconds: Double)
    fun release()
}

@Composable
expect fun VideoPlayerSurface(controller: PlayerController, modifier: Modifier = Modifier)
