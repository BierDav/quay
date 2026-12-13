package quay.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
actual fun VideoPlayerSurface(controller: PlayerController, modifier: Modifier) {
    // Skeleton surface: Media3 PlayerView binding lands in the playback feature milestone.
    Box(modifier = modifier.background(Color.Black))
}
