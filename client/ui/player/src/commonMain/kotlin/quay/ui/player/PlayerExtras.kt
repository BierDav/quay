package quay.ui.player

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * What a platform adds to [PlayerScreen] for one session: buttons in the top bar (picture in picture,
 * AirPlay, Cast), where the video plays while it isn't here, and when the controls must stay up.
 */
interface PlayerExtras {
    /** Where the video plays instead of this window, or null while it plays here. */
    val elsewhere: PlayerElsewhere? get() = null

    /**
     * Whether the video plays where the window needn't show it (picture in picture, a TV): the player then leaves the
     * window to the app underneath and goes on playing, and comes back once the video does.
     */
    val away: Boolean get() = false

    /**
     * Docks the video in a corner of a TV's pages when Back leaves the player, so it plays on there. Returns whether
     * it did; otherwise Back closes the player, as it does everywhere but on a TV.
     */
    fun dockOnBack(): Boolean = false

    /**
     * Whether the window shows the video alone, with nothing of the HUD over it: Android's picture in picture, which
     * plays on in a small window of the player's own.
     */
    val videoOnly: Boolean get() = false

    /** Native video sits below Compose and cannot be sampled for the controls' background blur. */
    val nativeVideo: Boolean get() = false

    /** Draws the host's video under the subtitles, with the shared surface available as a fallback. */
    @Composable
    fun VideoSurface(zoom: VideoZoom, modifier: Modifier = Modifier, fallback: @Composable () -> Unit) {
        fallback()
    }

    /** Whether the controls stay up for now, e.g. while one of the host's menus is open. */
    val pinsControls: Boolean get() = false

    /** The host's buttons, drawn before the player's own, best with [PlayerIconButton]. */
    @Composable
    fun RowScope.Actions() {
    }

    /**
     * Whether the player shows the Connect button, whose side card ([ConnectPanel]) lists where else the video
     * can play, as the Connect bar does ([ConnectPlayerPanel]): the profile's Quay devices and the receivers to cast
     * to (AirPlay, Cast).
     */
    val hasConnect: Boolean get() = false

    /** The Connect button's icon: a screen and a phone, or the host's while it plays elsewhere (Cast's, connected). */
    val connectIcon: ImageVector get() = Icons.Rounded.Devices

    /** The Connect side card's content; [close] closes the card. */
    @Composable
    fun ColumnScope.ConnectPanel(close: () -> Unit) {
    }

    /** No extras. */
    companion object None : PlayerExtras
}

/**
 * Where the video plays while it isn't in the player's window: [label] ("Playing on Living Room") with the
 * receiver's [icon] (AirPlay, Cast, picture in picture). The controls stay up meanwhile. A receiver that
 * plays on its own (Cast) passes whether it is [playing] and how to [togglePlay] it; otherwise the play
 * button drives the session's player as usual.
 */
class PlayerElsewhere(
    val label: @Composable () -> String,
    val icon: ImageVector,
    val playing: Boolean? = null,
    val togglePlay: (() -> Unit)? = null,
)
