package quay.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
actual fun VideoPlayerSurface(controller: PlayerController, modifier: Modifier) {
    // The browser plays full videos in an HTML <video> overlay (:app:web), not in the Compose canvas.
    Box(modifier = modifier.background(Color.Black))
}
