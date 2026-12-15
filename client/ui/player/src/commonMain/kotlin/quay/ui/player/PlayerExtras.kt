package quay.ui.player

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable

/**
 * What a platform adds to [PlayerScreen] for one session: buttons in the top bar (picture in picture,
 * AirPlay, Cast) and, while the video plays somewhere else, where that is.
 */
interface PlayerExtras {
    /**
     * Where the video plays instead of this window ("Playing in picture in picture"), or null while it
     * plays here. The player shows it over the show's cover in place of the video.
     */
    val videoElsewhere: String? get() = null

    /** The host's buttons, drawn before the player's own, best with [PlayerIconButton]. */
    @Composable
    fun RowScope.Actions() {
    }

    /** No extras. */
    companion object None : PlayerExtras
}
