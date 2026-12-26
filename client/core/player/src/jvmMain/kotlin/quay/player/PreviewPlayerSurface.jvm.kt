package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import java.awt.GraphicsEnvironment
import dev.nucleusframework.mediaplayer.VideoPlayerSurface as NucleusVideoPlayerSurface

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

    val visible by rememberUpdatedState(active)
    val playback = remember { snapshotFlow { visible } }
    val state = rememberPreviewPlayer(streamUrl, startPositionSeconds, muted, playback, onFirstFrame)
    NucleusVideoPlayerSurface(
        playerState = state,
        modifier = modifier,
        contentScale = ContentScale.Crop,
    )
}
