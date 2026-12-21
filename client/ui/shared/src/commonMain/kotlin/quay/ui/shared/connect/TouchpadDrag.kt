package quay.ui.shared.connect

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * A touchpad (two fingers) or mouse wheel moving the Connect bar as a finger's drag does. Neither presses a pointer,
 * so a drag starts with the first event on the bar ([barScrolls]) or past the open list's ends ([listScrolls]) and
 * ends once the events stop for [SCROLL_IDLE_MS] (a touchpad's momentum carries it on until it runs out) or the
 * touchpad says the fingers lifted. The events land wherever the cursor rests while the bar moves away from it, so
 * while a drag runs ([active]) the app around both the pages and the bar ([touchpadCapture]) takes them all for it.
 * It times the idle end in the overlay's [scope] ([AttachTouchpad]).
 */
@Stable
internal class TouchpadDrag {
    var active by mutableStateOf(false)
        private set

    var scope: CoroutineScope? = null

    private var drag: AxisDrag? = null
    private var idle: Job? = null

    /**
     * Takes [event], consuming it, if it is a touchpad or wheel one for the running drag, or for the drag [start]
     * makes from its first movement. One unit of a wheel's delta moves [step] pixels.
     */
    fun take(event: PointerEvent, step: Float, start: (Offset) -> AxisDrag? = { null }) {
        // Already taken further out (by [touchpadCapture]) for the running drag.
        if (event.changes.any { it.isConsumed } || lifted(event)) return
        val delta = event.scrolled(step) ?: return
        val current = drag ?: start(delta)?.also {
            drag = it
            active = true
        } ?: return
        event.changes.forEach { it.consume() }
        if (current.scroll(delta, event.changes.firstOrNull()?.uptimeMillis ?: 0L)) {
            idle?.cancel()
            idle = scope?.launch {
                delay(SCROLL_IDLE_MS)
                end()
            }
        } else {
            end()
        }
    }

    /** Whether [event] says the touchpad's fingers lifted; it ends the running drag then. */
    private fun lifted(event: PointerEvent): Boolean {
        if (event.type != PointerEventType.PanEnd) return false
        if (drag != null) {
            event.changes.forEach { it.consume() }
            end()
        }
        return true
    }

    /** Ends the running drag, settling the bar as a finger's release would; [cancelled] when its handler goes away. */
    fun end(cancelled: Boolean = false) {
        idle?.cancel()
        idle = null
        val current = drag ?: return
        drag = null
        active = false
        current.end(cancelled)
    }
}

/** Lets [touchpad] time its drags in this composition's scope; a drag still running when it goes away is given up. */
@Composable
internal fun AttachTouchpad(touchpad: TouchpadDrag) {
    val scope = rememberCoroutineScope()
    DisposableEffect(touchpad, scope) {
        touchpad.scope = scope
        onDispose {
            touchpad.end(cancelled = true)
            touchpad.scope = null
        }
    }
}

/** A [TouchpadDrag] of its own, attached here. */
@Composable
internal fun rememberTouchpadDrag(): TouchpadDrag = remember { TouchpadDrag() }.also { AttachTouchpad(it) }

/**
 * Around both the pages and the Connect bar, while [touchpad] drags: takes every touchpad and wheel event for it,
 * wherever the cursor rests, before anything under it scrolls. A press ends the drag and goes on to what it pressed.
 */
internal fun Modifier.touchpadCapture(touchpad: TouchpadDrag): Modifier = pointerInput(touchpad) {
    val step = wheelStep.toPx()
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            when {
                !touchpad.active -> Unit
                event.type == PointerEventType.Press -> touchpad.end()
                else -> touchpad.take(event, step)
            }
        }
    }
}

/** The bar's touchpad and wheel drags: they seek sideways and open or close it up and down, as a finger's do. */
internal fun Modifier.barScrolls(touchpad: TouchpadDrag, gestures: () -> BarGestures): Modifier =
    pointerInput(touchpad) {
        val step = wheelStep.toPx()
        awaitPointerEventScope {
            while (true) {
                touchpad.take(awaitPointerEvent(), step) {
                    AxisDrag(gestures(), 0f, size.width.toFloat(), size.height.toFloat())
                }
            }
        }
    }

/**
 * The open list's touchpad and wheel drags past its ends, which move the bar as [ListOverscroll] does a finger's. Only
 * a swipe that starts at an end does, so a scroll whose momentum runs into an end leaves the bar be. They are taken
 * before the list sees them: it scrolls nothing at an end, so it would hand them on to nothing.
 */
internal fun Modifier.listScrolls(touchpad: TouchpadDrag, list: ScrollState, gestures: () -> BarGestures): Modifier =
    pointerInput(touchpad, list) {
        val step = wheelStep.toPx()
        awaitPointerEventScope {
            var last = Long.MIN_VALUE / 2
            var atTop = false
            var atEnd = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val time = event.changes.firstOrNull()?.uptimeMillis ?: 0L
                if (event.type == PointerEventType.PanStart ||
                    (event.type.isScroll() && time - last > SCROLL_IDLE_MS)
                ) {
                    atTop = !list.canScrollBackward
                    atEnd = !list.canScrollForward
                }
                if (event.type.isScroll()) last = time
                touchpad.take(event, step) { delta ->
                    val down = delta.y > 0f && atTop && !list.canScrollBackward
                    val up = delta.y < 0f && atEnd && !list.canScrollForward
                    if (abs(delta.y) > abs(delta.x) && (down || up)) {
                        AxisDrag(gestures(), 0f, size.width.toFloat(), size.height.toFloat())
                    } else {
                        null
                    }
                }
            }
        }
    }

/** The open list's drags on the bar: up and down only. */
internal fun listGestures(drag: OpenDrag, fling: Float) = BarGestures(
    onSeekStart = {},
    onSeek = {},
    onSeekEnd = {},
    onVertical = drag::move,
    onVerticalEnd = { drag.end(it, fling) },
    onVerticalStart = drag::start,
    onVerticalCancel = drag::abort,
)

private fun PointerEventType.isScroll() =
    this == PointerEventType.Scroll || this == PointerEventType.PanStart || this == PointerEventType.PanMove

/**
 * How far this touchpad or wheel event moves the content, as a finger dragging it would; null for other events. As
 * Compose's own scrolling does, a wheel's delta is turned around, and so is a touchpad pan's.
 */
internal fun PointerEvent.scrolled(step: Float): Offset? {
    if (!type.isScroll()) return null
    return changes.fold(Offset.Zero) { sum, change ->
        sum - if (type == PointerEventType.Scroll) change.scrollDelta * step else change.panOffset
    }
}

/** A touchpad or wheel drag ends once its events stop for this long. */
internal const val SCROLL_IDLE_MS = 90L
