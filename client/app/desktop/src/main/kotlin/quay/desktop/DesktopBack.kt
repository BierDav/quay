package quay.desktop

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** What trackpad scrolling and the back swipe tell each other. */
internal interface TrackpadBackLink {
    /**
     * Called when a sideways pull reaches nothing that scrolls that way; true when the back swipe takes it
     * (there is somewhere to go back to, and the fingers move toward it).
     */
    var onBackPull: () -> Boolean

    /** The back swipe took the gesture: stretches let go. */
    fun endPan()
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DesktopBack(
    windowHandle: Long?,
    edgeWidth: Float,
    trackpad: TrackpadBackLink,
    content: @Composable (Modifier) -> Unit,
) {
    val owner = rememberNavigationEventDispatcherOwner()
    val scope = rememberCoroutineScope()
    val width = LocalWindowInfo.current.containerSize.width
    val contentWidth by rememberUpdatedState(with(LocalDensity.current) { width.toDp().value - 92f })
    val input = remember(edgeWidth) {
        DesktopBackInput(
            edgeWidth,
            normalizeDistance = { it / contentWidth.coerceAtLeast(1f) },
            scope = scope,
            onCapture = trackpad::endPan,
        )
    }
    // A sideways pull that nothing under the fingers can scroll goes back, wherever it starts.
    DisposableEffect(trackpad, input) {
        trackpad.onBackPull = input::pullBack
        onDispose { trackpad.onBackPull = { false } }
    }
    DisposableEffect(owner, input, windowHandle) {
        val dispatcher = owner.navigationEventDispatcher
        dispatcher.addInput(input)
        val monitor = windowHandle?.let { MacTrackpadBack.installIfAvailable(it, input) } ?: 0L
        onDispose {
            if (monitor != 0L) MacTrackpadBack.remove(monitor)
            input.cancel()
            dispatcher.removeInput(input)
        }
    }
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
        content(
            Modifier.pointerInput(input) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val isBackButton = event.button == PointerButton.Back
                        if (isBackButton && input.onBackButton(event.type != PointerEventType.Release)) {
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            },
        )
    }
}

internal class DesktopBackInput(
    private val edgeWidth: Float,
    private val normalizeDistance: (Float) -> Float,
    private val scope: CoroutineScope,
    private val onCapture: () -> Unit = {},
    private val clock: () -> Long = System::nanoTime,
) : NavigationEventInput() {
    private var canGoBack = false
    private var candidate = false

    /** The latest sideways movement of the fingers, positive toward the right. */
    private var lastDx = 0f

    /** Whether, this gesture, scrolling found nothing to take a pull toward the start. */
    private var pulledBack = false
    private var started = false
    private var detached = false
    private var horizontal = 0f
    private var vertical = 0f
    private var touchX = 0f
    private var shown = 0f
    private var velocity = 0f
    private var springJob: Job? = null

    /** How fast the fingers last moved sideways, in points per second, and when. */
    private var swipeVelocity = 0f
    private var lastMoveAt = 0L

    /** Fingers on the trackpad, as the trackpad itself reports them; -1 until it has. */
    private var fingers = UNKNOWN_FINGERS

    /** A swipe whose scroll gesture macOS ended while the fingers stayed on the trackpad. */
    private var held = false

    override fun onHasEnabledHandlersChanged(hasEnabledHandlers: Boolean) {
        canGoBack = hasEnabledHandlers
    }

    fun onBackButton(pressed: Boolean): Boolean {
        if (!canGoBack) return false
        if (!pressed) {
            cancel()
            dispatchOnBackCompleted()
        }
        return true
    }

    fun cancel() {
        if (started) dispatchOnBackCancelled()
        reset()
    }

    // Called on the AppKit thread by the window's local NSEvent monitor.
    @Suppress("unused")
    fun onScroll(phase: Int, x: Float, dx: Float, dy: Float): Int {
        if (dx != 0f) lastDx = dx
        if (phase == BEGAN) begin(x)
        if (phase == ENDED || phase == CANCELLED) return end(phase)
        if (!(candidate || pulledBack) || !canGoBack) return PASS

        horizontal += dx
        vertical += dy
        if (!started && !startIfHorizontal()) return PASS
        return followSwipe(dx)
    }

    private fun begin(x: Float) {
        if (held) {
            // The same fingers move again: the held swipe goes on.
            held = false
            return
        }
        cancel()
        candidate = canGoBack && x in 0f..edgeWidth
        touchX = x
    }

    /**
     * Called from Compose when the gesture pulls toward the start and nothing under the fingers can scroll
     * that way any more: from here on it may turn into a back swipe, measured from this point.
     */
    fun pullBack(): Boolean {
        if (started || pulledBack) return true
        if (!canGoBack || lastDx <= 0f) return false
        pulledBack = true
        horizontal = 0f
        vertical = 0f
        return true
    }

    private fun end(phase: Int): Int {
        // macOS ends a scroll gesture once the fingers rest for a moment, lifted or not. While the trackpad
        // still feels them, the swipe waits for them to lift (or move on) instead.
        if (phase == ENDED && started && fingers > 0) {
            held = true
            return CONSUME
        }
        return finish(commit = phase == ENDED && releaseCommits())
    }

    /** Called on the AppKit thread with the number of fingers on the trackpad, whenever it changes. */
    @Suppress("unused")
    fun onFingers(count: Int) {
        fingers = count
        if (count == 0 && held) {
            held = false
            finish(commit = releaseCommits())
        }
    }

    private fun followSwipe(dx: Float): Int {
        // Like Safari: the page follows the fingers one to one, and whether it goes back is decided on release.
        val now = clock()
        val seconds = (now - lastMoveAt) / NANOS_PER_SECOND
        if (lastMoveAt != 0L && seconds > 0f) {
            swipeVelocity = VELOCITY_SMOOTHING * swipeVelocity + (1f - VELOCITY_SMOOTHING) * dx / seconds
        }
        lastMoveAt = now
        val distance = horizontal.coerceAtLeast(0f)
        show(distance)
        // A tick as the swipe passes the point where letting go goes back, either way.
        val commits = normalizeDistance(distance) >= COMMIT_PROGRESS
        val crossed = commits != detached
        detached = commits
        return if (crossed) CLICK else CONSUME
    }

    /** On release: back past the commit point unless flicked back toward the start, or on a flick toward it. */
    private fun releaseCommits(): Boolean {
        val fling = if (clock() - lastMoveAt < FLING_WINDOW_NANOS) swipeVelocity else 0f
        return canGoBack && (fling > FLING_VELOCITY || (detached && fling > -FLING_VELOCITY))
    }

    private fun startIfHorizontal(): Boolean {
        val verticalTravel = abs(vertical)
        val verticalIntent = verticalTravel > INTENT_DISTANCE && verticalTravel >= horizontal
        if (verticalIntent || horizontal < -INTENT_DISTANCE) {
            candidate = false
            pulledBack = false
        }
        val eligible = candidate || pulledBack
        if (!eligible || horizontal < INTENT_DISTANCE || horizontal < verticalTravel * 2f) return false
        started = true
        onCapture()
        dispatchOnBackStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, touchX = touchX))
        return true
    }

    private fun finish(commit: Boolean): Int {
        candidate = false
        pulledBack = false
        if (!started) return PASS
        if (commit) {
            reset()
            dispatchOnBackCompleted()
        } else {
            springTo(0f, CANCEL_STIFFNESS, 1f, ::cancel)
        }
        return CONSUME
    }

    private fun springTo(distance: Float, stiffness: Float, damping: Float, onEnd: () -> Unit = {}) {
        springJob?.cancel()
        springJob = scope.launch {
            animate(shown, distance, velocity, spring(dampingRatio = damping, stiffness = stiffness)) {
                    value,
                    velocity,
                ->
                this@DesktopBackInput.velocity = velocity
                show(value)
            }
            velocity = 0f
            onEnd()
        }
    }

    private fun show(distance: Float) {
        shown = distance
        dispatchOnBackProgressed(
            NavigationEvent(
                swipeEdge = NavigationEvent.EDGE_LEFT,
                progress = normalizeDistance(distance).coerceIn(0f, 1f),
                touchX = touchX,
            ),
        )
    }

    private fun reset() {
        springJob?.cancel()
        springJob = null
        candidate = false
        pulledBack = false
        started = false
        detached = false
        held = false
        horizontal = 0f
        vertical = 0f
        shown = 0f
        velocity = 0f
        swipeVelocity = 0f
        lastMoveAt = 0L
    }

    private companion object {
        const val BEGAN = 1
        const val ENDED = 2
        const val CANCELLED = 3
        const val PASS = 0
        const val CONSUME = 1
        const val CLICK = 2
        const val INTENT_DISTANCE = 20f
        const val UNKNOWN_FINGERS = -1

        /** How far across (of the content's width) letting go goes back. */
        const val COMMIT_PROGRESS = 0.3f

        /** A flick this fast (points per second) decides on its own, within this long of letting go. */
        const val FLING_VELOCITY = 400f
        const val FLING_WINDOW_NANOS = 80_000_000L
        const val VELOCITY_SMOOTHING = 0.6f
        const val NANOS_PER_SECOND = 1_000_000_000f
        const val CANCEL_STIFFNESS = 600f
    }
}

private object MacTrackpadBack {
    fun installIfAvailable(window: Long, input: DesktopBackInput): Long =
        if (MacNative.loaded) install(window, input) else 0L

    private external fun install(window: Long, input: DesktopBackInput): Long
    external fun remove(monitor: Long)
}
