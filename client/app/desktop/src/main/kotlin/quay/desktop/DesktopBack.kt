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
import kotlin.math.roundToInt

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DesktopBack(
    windowHandle: Long?,
    edgeWidth: Float,
    onTrackpadCapture: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val owner = rememberNavigationEventDispatcherOwner()
    val scope = rememberCoroutineScope()
    val width = LocalWindowInfo.current.containerSize.width
    val contentWidth by rememberUpdatedState(with(LocalDensity.current) { width.toDp().value - 92f })
    val onCapture by rememberUpdatedState(onTrackpadCapture)
    val input = remember(edgeWidth) {
        DesktopBackInput(
            edgeWidth,
            normalizeDistance = { it / contentWidth.coerceAtLeast(1f) },
            scope = scope,
            onCapture = { onCapture() },
        )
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
    private var started = false
    private var detached = false
    private var horizontal = 0f
    private var vertical = 0f
    private var touchX = 0f
    private var lastTick = 0L
    private var shown = 0f
    private var velocity = 0f
    private var springJob: Job? = null
    private var snapStiffness = 800f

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
        if (phase == BEGAN) begin(x)
        if (phase == ENDED || phase == CANCELLED) return end(phase)
        if (!candidate || !canGoBack) return PASS

        horizontal += dx
        vertical += dy
        if (!started && !startIfHorizontal()) return PASS
        return followSwipe()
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

    private fun end(phase: Int): Int {
        // macOS ends a scroll gesture once the fingers rest for a moment, lifted or not. While the trackpad
        // still feels them, the swipe waits for them to lift (or move on) instead.
        if (phase == ENDED && started && fingers > 0) {
            held = true
            return CONSUME
        }
        return finish(commit = phase == ENDED && detached && canGoBack)
    }

    /** Called on the AppKit thread with the number of fingers on the trackpad, whenever it changes. */
    @Suppress("unused")
    fun onFingers(count: Int) {
        fingers = count
        if (count == 0 && held) {
            held = false
            finish(commit = detached && canGoBack)
        }
    }

    private fun followSwipe(): Int {
        // Match Prism's former Inbox panel: half travel until 144 pt, full after
        // detaching, and reattach at 112 pt so small reversals do not chatter.
        val nextDetached = if (detached) horizontal > REATTACH_DISTANCE else horizontal >= DETACH_DISTANCE
        val crossed = nextDetached != detached
        detached = nextDetached
        if (crossed) snapStiffness = if (detached) 800f else 850f
        val distance = horizontal.coerceAtLeast(0f) * if (detached) 1f else 0.5f
        if (crossed || springJob?.isActive == true) {
            springTo(distance, snapStiffness, 0.95f)
        } else {
            show(distance)
        }
        return when {
            crossed -> CLICK
            detached -> CONSUME
            else -> pullTick()
        }
    }

    private fun pullTick(): Int {
        val now = clock()
        if (now - lastTick < 60_000_000L || horizontal <= 0f) return CONSUME
        lastTick = now
        return SOFT_TICK + (50f * horizontal / DETACH_DISTANCE).roundToInt()
    }

    private fun startIfHorizontal(): Boolean {
        val verticalTravel = abs(vertical)
        val verticalIntent = verticalTravel > INTENT_DISTANCE && verticalTravel >= horizontal
        if (verticalIntent || horizontal < -INTENT_DISTANCE) candidate = false
        if (!candidate || horizontal < INTENT_DISTANCE || horizontal < verticalTravel * 2f) return false
        started = true
        onCapture()
        dispatchOnBackStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, touchX = touchX))
        return true
    }

    private fun finish(commit: Boolean): Int {
        candidate = false
        if (!started) return PASS
        if (commit) {
            reset()
            dispatchOnBackCompleted()
        } else {
            springTo(0f, 550f, 0.52f, ::cancel)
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
        started = false
        detached = false
        held = false
        horizontal = 0f
        vertical = 0f
        shown = 0f
        velocity = 0f
        lastTick = 0L
    }

    private companion object {
        const val BEGAN = 1
        const val ENDED = 2
        const val CANCELLED = 3
        const val PASS = 0
        const val CONSUME = 1
        const val CLICK = 2
        const val SOFT_TICK = 3
        const val INTENT_DISTANCE = 20f
        const val DETACH_DISTANCE = 144f
        const val REATTACH_DISTANCE = 112f
        const val UNKNOWN_FINGERS = -1
    }
}

private object MacTrackpadBack {
    fun installIfAvailable(window: Long, input: DesktopBackInput): Long =
        if (MacNative.loaded) install(window, input) else 0L

    private external fun install(window: Long, input: DesktopBackInput): Long
    external fun remove(monitor: Long)
}
