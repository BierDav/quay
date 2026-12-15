package quay.ui.player

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * What a platform adds to [PlayerScreen] for one session: buttons in the top bar (picture in picture,
 * AirPlay, Cast), where the video plays while it isn't here, and when the controls must stay up.
 */
interface PlayerExtras {
    /** Where the video plays instead of this window, or null while it plays here. */
    val elsewhere: PlayerElsewhere? get() = null

    /** Whether the controls stay up for now, e.g. while one of the host's menus is open. */
    val pinsControls: Boolean get() = false

    /** The host's buttons, drawn before the player's own, best with [PlayerIconButton]. */
    @Composable
    fun RowScope.Actions() {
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
    val label: String,
    val icon: ImageVector,
    val playing: Boolean? = null,
    val togglePlay: (() -> Unit)? = null,
)
