package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Lightweight, in-place video surface for muted home hero previews. Plays a short clip starting at
 * [startPositionSeconds], loops cleanly, and calls [onFirstFrame] once video frames are rendering so the caller
 * can cross-fade from the static backdrop.
 */
@Composable
expect fun PreviewPlayerSurface(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier = Modifier,
)
