package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import dev.nucleusframework.mediaplayer.VideoPlayerState

/**
 * The player's video alone, without Nucleus's stock subtitle layer (which pins subtitles to the bottom
 * edge) where the platform allows it; see [playerOwnsSubtitles].
 */
@Composable
internal expect fun PlayerVideoSurface(
    player: VideoPlayerState,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
)

/** Whether [PlayerVideoSurface] leaves subtitles to the player screen, which lifts them over the HUD. */
internal expect val playerOwnsSubtitles: Boolean

/** The name of the language [tag] (a BCP 47 tag) in the user's own language. */
internal expect fun displayLanguage(tag: String): String
