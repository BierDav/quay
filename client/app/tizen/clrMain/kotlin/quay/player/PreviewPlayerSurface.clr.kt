package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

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
    val player = rememberPreviewPlayer(inOneCodec(streamUrl), startPositionSeconds, muted, active, onFirstFrame)
    if (player.isPlaying && player.error == null) TvVideoSurface(player, ContentScale.Crop, modifier)
}
