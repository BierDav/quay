package quay.player

import androidx.compose.runtime.Composable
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

    val state = rememberPreviewPlayer(streamUrl, startPositionSeconds, muted, active, onFirstFrame)
    NucleusVideoPlayerSurface(
        playerState = state,
        modifier = modifier,
        contentScale = ContentScale.Crop,
    )
}
