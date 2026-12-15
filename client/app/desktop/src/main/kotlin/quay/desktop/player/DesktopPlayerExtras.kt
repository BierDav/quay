package quay.desktop.player

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import quay.desktop.pip.AirPlayButton
import quay.desktop.pip.MacAirPlay
import quay.desktop.pip.MacPictureInPicture
import quay.desktop.pip.PictureInPictureButton
import quay.desktop.pip.rememberMacAirPlay
import quay.desktop.pip.rememberMacPictureInPicture
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerSession

/** The macOS player's picture in picture and AirPlay, wired to [session]. */
private class DesktopPlayerExtras(private val pip: MacPictureInPicture, private val airPlay: MacAirPlay) :
    PlayerExtras {
    override val videoElsewhere: String?
        get() = when {
            pip.isActive -> "Playing in picture in picture"
            airPlay.isActive -> "Playing on AirPlay"
            else -> null
        }

    @Composable
    override fun RowScope.Actions() {
        AirPlayButton(airPlay)
        PictureInPictureButton(pip)
    }
}

/** Publishes [session] to Now Playing and gives it picture in picture and AirPlay in [window]. */
@Composable
internal fun rememberDesktopPlayerExtras(session: PlayerSession, window: TaoPlayerWindow): PlayerExtras {
    NowPlayingEffect(session)
    val player = session.player
    // The panel's buttons go through the session, so its state (and saved progress) follows them.
    val pip = rememberMacPictureInPicture(
        player = player,
        nsWindow = window::nsWindow,
        onPlay = { if (!player.isPlaying) session.togglePlay() },
        onPause = { if (player.isPlaying) session.togglePlay() },
        onStop = { if (player.isPlaying) session.togglePlay() },
        onSkip = { seconds -> session.seekBy((seconds * MILLIS_PER_SECOND).toLong()) },
    )
    val airPlay = rememberMacAirPlay(player, window::nsWindow)
    return remember(pip, airPlay) { DesktopPlayerExtras(pip, airPlay) }
}

private const val MILLIS_PER_SECOND = 1_000
