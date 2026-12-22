package quay.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import quay.ui.shared.ForwardHistory
import kotlin.math.abs

/** What trackpad scrolling and the back swipe tell each other. */
internal interface TrackpadBackLink {
    /**
     * Called when a sideways pull reaches nothing that scrolls that way; true when the back swipe takes it
     * (there is somewhere to go back to, and the fingers move toward it). A pull the other way stays a
     * stretch, and may go forward once the fingers lift.
     */
    var onSidewaysPull: () -> Boolean

    /** Fingers came down on the trackpad to scroll: what still flings holds still under them. */
    fun touch()

    /** They left the trackpad again, wherever the pointer is: what they held still settles. */
    fun lift()

    /** The back swipe took the gesture: stretches let go. */
    fun endPan()
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DesktopBack(
    windowHandle: Long?,
    edgeWidth: Float,
    trackpad: TrackpadBackLink,
    forward: ForwardHistory,
    content: @Composable (Modifier) -> Unit,
) {
    val owner = rememberNavigationEventDispatcherOwner()
    val width = LocalWindowInfo.current.containerSize.width
    val contentWidth by rememberUpdatedState(with(LocalDensity.current) { width.toDp().value - 92f })
    val input = remember(edgeWidth) {
        DesktopBackInput(
            edgeWidth,
            normalizeDistance = { it / contentWidth.coerceAtLeast(1f) },
            onTouch = trackpad::touch,
            onLift = trackpad::lift,
            onCapture = trackpad::endPan,
            canGoForward = { forward.canGoForward },
        )
    }
    // A sideways pull that nothing under the fingers can scroll goes back (or forward), wherever it starts.
    DisposableEffect(trackpad, input) {
        trackpad.onSidewaysPull = input::pullSideways
        onDispose { trackpad.onSidewaysPull = { false } }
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
    private val onTouch: () -> Unit = {},
    private val onLift: () -> Unit = {},
    private val onCapture: () -> Unit = {},
    private val clock: () -> Long = System::nanoTime,
    private val canGoForward: () -> Boolean = { false },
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

    /** How fast the fingers last moved sideways, in points per second, and when. */
    private var swipeVelocity = 0f
    private var lastMoveAt = 0L

    /** A pull toward the left that nothing scrolls, and how far it has gone: letting go far enough goes forward. */
    private var forwardPulled = false
    private var forwardTravel = 0f
    private var forwardHeld = false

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
        if (forwardPulled) dispatchOnForwardCancelled()
        reset()
    }

    // Called on the AppKit thread by the window's local NSEvent monitor.
    @Suppress("unused")
    fun onScroll(phase: Int, x: Float, dx: Float, dy: Float): Int {
        followTouch(phase)
        if (dx != 0f) lastDx = dx
        if (phase == BEGAN) begin(x)
        if (phase == ENDED || phase == CANCELLED) return end(phase)
        if (forwardPulled) followForward(dx)
        if (!(candidate || pulledBack) || !canGoBack) return PASS

        horizontal += dx
        vertical += dy
        if (!started && !startIfHorizontal()) return PASS
        return followSwipe(dx)
    }

    private fun followTouch(phase: Int) = when (phase) {
        MAY_BEGIN, BEGAN -> onTouch()

        CANCELLED -> onLift()

        // Fingers that only rest still hold the content; onFingers tells when they lift.
        ENDED -> if (fingers <= 0) onLift() else Unit

        else -> Unit
    }

    private fun begin(x: Float) {
        if (held || forwardHeld) {
            // The same fingers move again: the held swipe goes on.
            held = false
            forwardHeld = false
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
    fun pullSideways(): Boolean = when {
        lastDx > 0f -> pullBack()

        lastDx < 0f -> {
            pullForward()
            false
        }

        else -> false
    }

    private fun pullForward() {
        if (started || forwardPulled || !canGoForward()) return
        forwardPulled = true
        forwardTravel = 0f
        swipeVelocity = 0f
        lastMoveAt = 0L
        dispatchOnForwardStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_RIGHT, touchX = touchX))
    }

    /** Like Safari, the next page comes in from the right under the fingers. */
    private fun followForward(dx: Float) {
        trackVelocity(dx)
        forwardTravel -= dx
        dispatchOnForwardProgressed(
            NavigationEvent(
                swipeEdge = NavigationEvent.EDGE_RIGHT,
                progress = normalizeDistance(forwardTravel).coerceIn(0f, 1f),
                touchX = touchX,
            ),
        )
    }

    /** Lets go of a forward pull: forward when it went far enough or flicked that way. */
    private fun releaseForward(lifted: Boolean) {
        val fling = if (clock() - lastMoveAt < FLING_WINDOW_NANOS) swipeVelocity else 0f
        val go = lifted && (normalizeDistance(forwardTravel) >= COMMIT_PROGRESS || fling < -FLING_VELOCITY)
        forwardPulled = false
        forwardHeld = false
        forwardTravel = 0f
        if (go) dispatchOnForwardCompleted() else dispatchOnForwardCancelled()
    }

    fun pullBack(): Boolean {
        if (started || pulledBack) return true
        if (!canGoBack || lastDx <= 0f) return false
        pulledBack = true
        horizontal = 0f
        vertical = 0f
        return true
    }

    private fun end(phase: Int): Int {
        if (forwardPulled) {
            // Like the back swipe, a forward pull waits for resting fingers to lift.
            if (phase == ENDED && fingers > 0) forwardHeld = true else releaseForward(lifted = phase == ENDED)
        }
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
        if (count == 0) onLift()
        if (count == 0 && forwardHeld) releaseForward(lifted = true)
        if (count == 0 && held) {
            held = false
            finish(commit = releaseCommits())
        }
    }

    private fun followSwipe(dx: Float): Int {
        // Like Safari: the page follows the fingers one to one, and whether it goes back is decided on release.
        trackVelocity(dx)
        val distance = horizontal.coerceAtLeast(0f)
        show(distance)
        detached = normalizeDistance(distance) >= COMMIT_PROGRESS
        return CONSUME
    }

    private fun trackVelocity(dx: Float) {
        val now = clock()
        val seconds = (now - lastMoveAt) / NANOS_PER_SECOND
        if (lastMoveAt != 0L && seconds > 0f) {
            swipeVelocity = VELOCITY_SMOOTHING * swipeVelocity + (1f - VELOCITY_SMOOTHING) * dx / seconds
        }
        lastMoveAt = now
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
        // Back is decided the moment the fingers let go; the page carries on from there at their speed.
        if (commit) complete() else cancel()
        return CONSUME
    }

    private fun complete() {
        reset()
        dispatchOnBackCompleted()
    }

    private fun show(distance: Float) {
        dispatchOnBackProgressed(
            NavigationEvent(
                swipeEdge = NavigationEvent.EDGE_LEFT,
                progress = normalizeDistance(distance).coerceIn(0f, 1f),
                touchX = touchX,
            ),
        )
    }

    private fun reset() {
        candidate = false
        pulledBack = false
        started = false
        detached = false
        held = false
        horizontal = 0f
        vertical = 0f
        swipeVelocity = 0f
        lastMoveAt = 0L
        forwardPulled = false
        forwardHeld = false
        forwardTravel = 0f
    }

    private companion object {
        const val BEGAN = 1
        const val ENDED = 2
        const val CANCELLED = 3
        const val MAY_BEGIN = 5
        const val PASS = 0
        const val CONSUME = 1
        const val INTENT_DISTANCE = 20f
        const val UNKNOWN_FINGERS = -1

        /** How far across (of the content's width) letting go goes back. */
        const val COMMIT_PROGRESS = 0.3f

        /** A flick this fast (points per second) decides on its own, within this long of letting go. */
        const val FLING_VELOCITY = 400f
        const val FLING_WINDOW_NANOS = 80_000_000L
        const val VELOCITY_SMOOTHING = 0.6f
        const val NANOS_PER_SECOND = 1_000_000_000f
    }
}

private object MacTrackpadBack {
    fun installIfAvailable(window: Long, input: DesktopBackInput): Long =
        if (MacNative.loaded) install(window, input) else 0L

    private external fun install(window: Long, input: DesktopBackInput): Long
    external fun remove(monitor: Long)
}
