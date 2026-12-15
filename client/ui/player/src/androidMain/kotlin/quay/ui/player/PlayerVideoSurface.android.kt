package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import java.util.Locale

// The phone app has its own Media3 player; this keeps the shared player compiling for Android.
internal actual val playerOwnsSubtitles: Boolean get() = false

@Composable
internal actual fun PlayerVideoSurface(player: VideoPlayerState, contentScale: ContentScale, modifier: Modifier) {
    VideoPlayerSurface(player, modifier, contentScale = contentScale)
}

internal actual fun displayLanguage(tag: String): String = Locale.forLanguageTag(tag).displayLanguage
