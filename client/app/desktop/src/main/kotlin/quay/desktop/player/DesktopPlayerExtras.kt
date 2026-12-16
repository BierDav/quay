package quay.desktop.player

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.filterNotNull
import quay.desktop.DesktopConnect
import quay.desktop.pip.MacAirPlay
import quay.desktop.pip.MacAirPlayTargets
import quay.desktop.pip.MacPictureInPicture
import quay.desktop.pip.PictureInPictureButton
import quay.desktop.pip.rememberMacAirPlay
import quay.desktop.pip.rememberMacPictureInPicture
import quay.ui.player.ConnectPlayerPanel
import quay.ui.player.PlayerElsewhere
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerSession

/** The macOS player's picture in picture, and Quay Connect with AirPlay among its receivers. */
private class DesktopPlayerExtras(
    private val pip: MacPictureInPicture,
    private val airPlay: MacAirPlay,
    private val connect: DesktopConnect,
) : PlayerExtras {
    override val elsewhere: PlayerElsewhere?
        get() = when {
            pip.isActive -> PlayerElsewhere("Playing in picture in picture", Icons.Rounded.PictureInPictureAlt)
            airPlay.isActive -> PlayerElsewhere("Playing on AirPlay", Icons.Rounded.Airplay)
            else -> null
        }

    override val pinsControls: Boolean get() = airPlay.pickerOpen

    override val hasConnect: Boolean get() = true

    /** The Connect bar's list, AirPlay included: its row opens the system's AirPlay menu for this player. */
    @Composable
    override fun ColumnScope.ConnectPanel(close: () -> Unit) {
        ConnectPlayerPanel(connect.connect, connect.cast, close)
    }

    @Composable
    override fun RowScope.Actions() {
        PictureInPictureButton(pip)
    }
}

/** Publishes [session] to Now Playing and gives it picture in picture and AirPlay in [window]. */
@Composable
internal fun rememberDesktopPlayerExtras(
    session: PlayerSession,
    window: TaoPlayerWindow,
    connect: DesktopConnect,
): PlayerExtras {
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
    AirPlayWhenReady(connect.cast, airPlay)
    return remember(pip, airPlay, connect) { DesktopPlayerExtras(pip, airPlay, connect) }
}

/**
 * Makes [airPlay] the one the Connect list's AirPlay row acts on while this player is open, and opens the AirPlay
 * menu as soon as the video is up when AirPlay was picked for it before ([MacAirPlayTargets.armed]): from the list
 * with no video open, or from another device.
 */
@Composable
private fun AirPlayWhenReady(targets: MacAirPlayTargets, airPlay: MacAirPlay) {
    DisposableEffect(targets, airPlay) {
        targets.player = airPlay
        onDispose { if (targets.player === airPlay) targets.player = null }
    }
    LaunchedEffect(targets, airPlay) {
        snapshotFlow { targets.armed?.takeIf { it.skip !== airPlay && airPlay.hasSession } }
            .filterNotNull()
            .collect {
                targets.armed = null
                airPlay.showPickerAtMouse()
            }
    }
}

private const val MILLIS_PER_SECOND = 1_000
