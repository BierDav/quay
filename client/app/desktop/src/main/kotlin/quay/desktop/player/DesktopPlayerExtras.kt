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
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.filterNotNull
import quay.desktop.DesktopConnect
import quay.desktop.pip.MacAirPlay
import quay.desktop.pip.MacAirPlayTargets
import quay.desktop.pip.MacPictureInPicture
import quay.desktop.pip.PictureInPictureButton
import quay.desktop.pip.PipPhase
import quay.desktop.pip.rememberMacAirPlay
import quay.desktop.pip.rememberMacPictureInPicture
import quay.ui.i18n.quayString
import quay.ui.player.ConnectPlayerPanel
import quay.ui.player.PlayerElsewhere
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerSession
import quay.ui.player.VideoZoom
import quay.ui.resources.Res
import quay.ui.resources.player_playing_on
import quay.ui.resources.player_playing_pip

/** The macOS player's picture in picture, and Quay Connect with AirPlay among its receivers. */
private class DesktopPlayerExtras(
    private val session: PlayerSession,
    private val pip: MacPictureInPicture,
    private val airPlay: MacAirPlay,
    private val connect: DesktopConnect,
) : PlayerExtras {
    override val elsewhere: PlayerElsewhere?
        get() = when {
            pip.isActive -> PlayerElsewhere({
                quayString(Res.string.player_playing_pip)
            }, Icons.Rounded.PictureInPictureAlt)

            airPlay.isActive -> PlayerElsewhere({
                quayString(Res.string.player_playing_on, "AirPlay")
            }, Icons.Rounded.Airplay)

            else -> null
        }

    // In the floating panel or on a TV the video needs nothing of the window, so the app has it back meanwhile; on its
    // way back from the panel it is the player's again.
    override val away: Boolean get() = pip.phase == PipPhase.ACTIVE || airPlay.isActive

    private val canEnterPip: Boolean
        get() = session.status.let { it.playing || (it.loading && it.playWhenReady) }

    override val nativeVideo: Boolean get() = videoSession != null

    private val videoSession: Long? get() = macVideoSession(session.player)

    @Composable
    override fun VideoSurface(zoom: VideoZoom, modifier: Modifier, fallback: @Composable () -> Unit) {
        val id = videoSession
        if (id == null) {
            fallback()
        } else {
            MacVideoSurface(id, session.aspect, zoom, modifier, fallback)
        }
    }

    override val pinsControls: Boolean get() = airPlay.pickerOpen

    override val hasConnect: Boolean get() = true

    /** The Connect bar's list, AirPlay included: its row opens the system's AirPlay menu for this player. */
    @Composable
    override fun ColumnScope.ConnectPanel(close: () -> Unit) {
        ConnectPlayerPanel(connect.connect, connect.targets, close)
    }

    @Composable
    override fun RowScope.Actions() {
        if (pip.isActive || canEnterPip) PictureInPictureButton(pip)
    }
}

/**
 * Publishes [session] to Now Playing and gives it picture in picture and AirPlay in [window]. Closing the picture in
 * picture panel [close]s the player: the app is what the window shows meanwhile, not the player to return to.
 */
@Composable
internal fun rememberDesktopPlayerExtras(
    session: PlayerSession,
    window: TaoPlayerWindow,
    connect: DesktopConnect,
    close: () -> Unit,
): PlayerExtras {
    NowPlayingEffect(session)
    val player = session.player
    // The panel's buttons go through the session, so its state (and saved progress) follows them.
    val pip = rememberMacPictureInPicture(
        player = player,
        nsWindow = window::nsWindow,
        playing = { session.status.playing },
        onPlay = session::play,
        onPause = session::pause,
        onStop = close,
        onSkip = { seconds -> session.seekBy((seconds * MILLIS_PER_SECOND).toLong()) },
    )
    val airPlay = rememberMacAirPlay(player, window::nsWindow)
    AirPlayWhenReady(connect.cast, airPlay)
    return remember(session, pip, airPlay, connect) { DesktopPlayerExtras(session, pip, airPlay, connect) }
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
