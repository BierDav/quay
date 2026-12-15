package quay.desktop.pip

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpRect
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.delay
import quay.desktop.MacNative

/**
 * AirPlay for one player: AVKit's route picker, opened under a Compose button, sends the player's AVPlayer
 * (video included) to the chosen receiver.
 */
@Stable
internal class MacAirPlay(private val player: VideoPlayerState, private val nsWindow: () -> Long?) {
    val isSupported: Boolean = MacNative.loaded && runCatching { MacPip.airPlaySupported() }.getOrDefault(false)

    /** Whether AirPlay receivers are around. Updated while [rememberMacAirPlay] is composed. */
    var routesAvailable by mutableStateOf(false)
        private set

    /** Whether the video plays on an AirPlay receiver (the window then gets no frames). */
    var isActive by mutableStateOf(false)
        private set

    /** Opens the AirPlay menu anchored to [anchor] (the button's bounds from the window's top left). */
    fun showPicker(anchor: DpRect): Boolean {
        if (!isSupported) return false
        val window = nsWindow() ?: return false
        // Without a session the menu still opens and routes this Mac's audio; with one it routes the video.
        val session = player.nativeSessionId() ?: NO_SESSION
        return MacPip.showAirPlayPicker(
            window,
            session,
            anchor.left.value.toDouble(),
            anchor.top.value.toDouble(),
            (anchor.right - anchor.left).value.toDouble(),
            (anchor.bottom - anchor.top).value.toDouble(),
        )
    }

    internal fun refresh() {
        routesAvailable = MacPip.airPlayRoutesAvailable()
        isActive = player.nativeSessionId()?.let(MacPip::airPlayActive) == true
    }

    internal fun release() {
        MacPip.airPlayStopDetecting()
        nsWindow()?.let(MacPip::releaseAirPlay)
    }

    private companion object {
        const val NO_SESSION = -1L
    }
}

/** Remembers AirPlay for [player] in the window [nsWindow] gives, watching for receivers while composed. */
@Composable
internal fun rememberMacAirPlay(player: VideoPlayerState, nsWindow: () -> Long?): MacAirPlay {
    val airPlay = remember(player) { MacAirPlay(player, nsWindow) }
    if (!airPlay.isSupported) return airPlay
    LaunchedEffect(airPlay) {
        while (true) {
            airPlay.refresh()
            delay(REFRESH_INTERVAL_MS)
        }
    }
    DisposableEffect(airPlay) {
        onDispose { airPlay.release() }
    }
    return airPlay
}

private const val REFRESH_INTERVAL_MS = 1_000L
