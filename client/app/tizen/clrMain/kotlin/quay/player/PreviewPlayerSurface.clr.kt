package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
actual fun PreviewPlayerSurface(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier,
) {
    if (!active) return
    // The TV can stop rendering as soon as it hides Quay. Pause even if Home never draws another frame.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val visible = remember(lifecycle) {
        lifecycle.currentStateFlow.map { it == Lifecycle.State.RESUMED }.distinctUntilChanged()
    }
    val player = rememberPreviewPlayer(inOneCodec(streamUrl), startPositionSeconds, muted, visible, onFirstFrame)
    if (player.isPlaying && player.error == null) TvVideoSurface(player, ContentScale.Crop, modifier)
}
