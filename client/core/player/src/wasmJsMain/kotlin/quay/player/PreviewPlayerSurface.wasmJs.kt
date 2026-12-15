package quay.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun PreviewPlayerSurface(
    streamUrl: String,
    startPositionSeconds: Double,
    muted: Boolean,
    active: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier,
) {
    // No muted hero previews in the browser: the Compose canvas cannot show an HTML <video>,
    // so the home hero keeps its static backdrop.
}
