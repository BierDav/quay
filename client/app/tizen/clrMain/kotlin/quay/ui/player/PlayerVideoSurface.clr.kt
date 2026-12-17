package quay.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import dev.nucleusframework.mediaplayer.VideoPlayerState
import System.Globalization.CultureInfo

// The Tizen player draws video on its own hardware plane under the GL window; Compose leaves the video's area
// transparent (a hole) and keeps drawing the subtitles itself, over the HUD.
internal actual val playerOwnsSubtitles: Boolean get() = true

@Suppress("UnusedParameter") // TODO(tizen-host): ask the Tizen player to place its video plane at this box's bounds.
@Composable
internal actual fun PlayerVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    Box(modifier)
}

internal actual fun displayLanguage(tag: String): String = try {
    CultureInfo.GetCultureInfo(tag).DisplayName
} catch (_: Exception) {
    tag
}
