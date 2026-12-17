package quay.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * No hero preview on the TV yet: the caller keeps showing its static backdrop, since [onFirstFrame] never fires.
 * The Tizen player (BierDav/dotktx.compose.tizen) can drive a muted preview once it exposes a video surface.
 */
@Suppress("UnusedParameter")
@Composable
actual fun PreviewPlayerSurface(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier,
) {
    Box(modifier)
}
