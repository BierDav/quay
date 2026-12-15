package quay.ui.player

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow

/** Pointer activity anywhere in the window, the title bar corner included. */
enum class PointerActivity { MOVED, LEFT }

/** The colored circle each traffic light draws; its frame is larger (20 × 21 pt windowed on recent macOS). */
val TrafficLightDiameter = 12.dp

/**
 * The traffic lights where Quay places them: one button's size as AppKit lays it out, and the distance
 * between neighbours, a little wider than AppKit's.
 */
data class TrafficLightMetrics(val width: Dp, val height: Dp, val spacing: Dp) {
    companion object {
        val Default = TrafficLightMetrics(20.dp, 21.dp, 22.dp)
    }
}

/**
 * What the player needs from the host window: Quay's macOS window, or the browser page. A page has no
 * traffic lights, title bar or window to move, so those default to doing nothing.
 */
interface PlayerWindow {
    val isFullscreen: Boolean

    /** Whether the window can go fullscreen at all (an iPhone's browser can't). */
    val canFullscreen: Boolean get() = true

    /** Whether the window draws traffic lights the player places next to its back button. */
    val hasTrafficLights: Boolean get() = false

    /** Whether dragging the player moves the window. */
    val movable: Boolean get() = false

    /**
     * Whether the window animates in and out of fullscreen (macOS), so the chrome moves along with it;
     * a browser page snaps, and so does the chrome.
     */
    val animatesFullscreen: Boolean get() = false

    /** Fullscreen transitions as they start, where the window is headed, and again as they end. */
    val fullscreenTransitions: Flow<FullscreenTransition>

    /** Real pointer movement (not the synthetic moves layout changes produce) and the pointer leaving. */
    val pointer: Flow<PointerActivity>

    fun setFullscreen(fullscreen: Boolean)

    /** Moves the window with the pointer that is currently pressed. */
    fun startDrag() {}

    /** Sizes the title bar so it can hold the traffic lights elsewhere; null gives Quay's own back. */
    fun setTitleBar(size: DpSize?) {}

    /**
     * Puts the close button's center [firstCenter] from the left edge and [centerFromTop] from the top,
     * the other two after it, at [alpha] opacity (fully transparent ones take no clicks). Meant to be
     * called every frame.
     */
    fun placeButtons(firstCenter: Dp, centerFromTop: Dp, alpha: Float) {}

    /** The real traffic-light size and spacing, when the native helpers can read them. */
    fun trafficLightMetrics(): TrafficLightMetrics? = null

    /**
     * Ends [placeButtons]: the traffic lights go back, visible, to where the window keeps them otherwise,
     * or to where Nucleus had them.
     */
    fun releaseButtons() {}

    fun hideCursorUntilMouseMoves()

    /** Keeps the cursor hidden, mouse moves or not, until called with false; then hidden until it moves. */
    fun holdCursorHidden(hold: Boolean) {}

    /** Remembers the window's size, then animates it to [aspectRatio] and locks it there. */
    fun enterMovieMode(aspectRatio: Float) {}

    /** Animates back to the size remembered by [enterMovieMode] and unlocks the aspect ratio. */
    fun exitMovieMode() {}
}
