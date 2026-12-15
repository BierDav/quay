package quay.ui.player

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlin.time.Clock

/** A fullscreen transition starting, or [finished], on its way into fullscreen if [entering]. */
data class FullscreenTransition(val entering: Boolean, val finished: Boolean)

/** Whether the player's window is fullscreen, for chrome that makes room for the traffic lights only outside it. */
@Stable
class FullscreenState(private val window: PlayerWindow) {
    /** Where the window is or is headed: flips when a transition starts, not when it ends. */
    var active by mutableStateOf(window.isFullscreen)
        private set

    /**
     * Set from the start of a transition until shortly after it has ended, while chrome that the
     * transition doesn't move holds still so it doesn't animate on top of the window's own animation.
     */
    var settling by mutableStateOf(false)
        private set
    private var transitionAt = 0L

    /** Whether the window can go fullscreen at all. */
    val canToggle: Boolean get() = window.canFullscreen

    fun toggle() = set(!active)

    fun set(fullscreen: Boolean) {
        transitioning(fullscreen)
        window.setFullscreen(fullscreen)
    }

    fun transitioning(fullscreen: Boolean) {
        active = fullscreen
        settling = true
        transitionAt = Clock.System.now().toEpochMilliseconds()
    }

    fun settled() {
        settling = false
    }

    /** Catches up with changes no transition reported, once any running transition is surely over. */
    fun sync() {
        val since = Clock.System.now().toEpochMilliseconds() - transitionAt
        if (since > TRANSITION_GRACE_MS) active = window.isFullscreen
        // A transition that never started (or never reported its end) doesn't hold the chrome for good.
        if (since > SETTLE_LIMIT_MS) settling = false
    }

    private companion object {
        const val TRANSITION_GRACE_MS = 1_500L
        const val SETTLE_LIMIT_MS = 3_000L
    }
}

@Composable
fun rememberFullscreen(window: PlayerWindow): FullscreenState {
    val state = remember(window) { FullscreenState(window) }
    // The green button and Ctrl-Cmd-F change fullscreen behind our back.
    LaunchedEffect(state) {
        window.fullscreenTransitions.collectLatest { transition ->
            if (!transition.finished) {
                state.transitioning(transition.entering)
            } else {
                delay(SETTLE_DELAY_MS)
                state.settled()
            }
        }
    }
    LaunchedEffect(state) {
        while (isActive) {
            delay(SYNC_INTERVAL_MS)
            state.sync()
        }
    }
    return state
}

private const val SYNC_INTERVAL_MS = 400L

/** How long after a transition has ended chrome held by [FullscreenState.settling] stays put. */
private const val SETTLE_DELAY_MS = 100L

/**
 * How Quay's window moves in and out of fullscreen: it animates the window itself (see PlayerWindow.m)
 * over macOS's transition time with an ease-in-out curve, and chrome that changes with fullscreen moves
 * along with it.
 */
fun <T> fullscreenMotion(): FiniteAnimationSpec<T> =
    tween(FULLSCREEN_TRANSITION_MS, easing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f))

/** macOS's fullscreen transition time, which it hands the window's animation. */
private const val FULLSCREEN_TRANSITION_MS = 500
