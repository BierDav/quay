package quay.desktop.player

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Airplay
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpRect
import quay.desktop.pip.MacAirPlay
import quay.desktop.pip.MacPictureInPicture
import quay.desktop.pip.PictureInPictureButton
import quay.desktop.pip.rememberMacAirPlay
import quay.desktop.pip.rememberMacPictureInPicture
import quay.ui.player.ConnectPlayerPanel
import quay.ui.player.PlayerElsewhere
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerReceiverRow
import quay.ui.player.PlayerSession
import quay.ui.shared.connect.QuayConnect

/** The macOS player's picture in picture, and Quay Connect with AirPlay among its receivers. */
private class DesktopPlayerExtras(
    private val pip: MacPictureInPicture,
    private val airPlay: MacAirPlay,
    private val connect: QuayConnect,
) : PlayerExtras {
    override val elsewhere: PlayerElsewhere?
        get() = when {
            pip.isActive -> PlayerElsewhere("Playing in picture in picture", Icons.Rounded.PictureInPictureAlt)
            airPlay.isActive -> PlayerElsewhere("Playing on AirPlay", Icons.Rounded.Airplay)
            else -> null
        }

    override val pinsControls: Boolean get() = airPlay.pickerOpen

    override val hasConnect: Boolean get() = true

    @Composable
    override fun ColumnScope.ConnectPanel(close: () -> Unit) {
        ConnectPlayerPanel(connect, close) {
            if (airPlay.isSupported) AirPlayRow(airPlay)
        }
    }

    @Composable
    override fun RowScope.Actions() {
        PictureInPictureButton(pip)
    }
}

/** AirPlay in the Connect card: opens the system's AirPlay menu next to the row. */
@Composable
private fun AirPlayRow(airPlay: MacAirPlay) {
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val density = LocalDensity.current
    PlayerReceiverRow(
        icon = Icons.Rounded.Airplay,
        label = "AirPlay",
        detail = when {
            airPlay.isActive -> "Playing over AirPlay"
            airPlay.routesAvailable -> "Apple TV and AirPlay speakers nearby"
            else -> "No AirPlay devices found"
        },
        onClick = {
            with(density) {
                airPlay.showPicker(
                    DpRect(bounds.left.toDp(), bounds.top.toDp(), bounds.right.toDp(), bounds.bottom.toDp()),
                )
            }
        },
        active = airPlay.isActive,
        modifier = Modifier.onGloballyPositioned { bounds = it.boundsInWindow() },
    )
}

/** Publishes [session] to Now Playing and gives it picture in picture and AirPlay in [window]. */
@Composable
internal fun rememberDesktopPlayerExtras(
    session: PlayerSession,
    window: TaoPlayerWindow,
    connect: QuayConnect,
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
    return remember(pip, airPlay, connect) { DesktopPlayerExtras(pip, airPlay, connect) }
}

private const val MILLIS_PER_SECOND = 1_000
