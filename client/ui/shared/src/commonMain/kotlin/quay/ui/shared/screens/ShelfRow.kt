package quay.ui.shared.screens

import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.ui.shared.tv.tvSnapScroll

/**
 * A horizontal shelf of cards that, flung by a finger, comes to rest with a card at its start: right at the
 * [contentPadding]'s start, so the first card in view lines up with the page's margin and the row's title above it.
 * A wheel or touchpad moves it freely until scrolling settles, then the nearest card lines up at the same margin.
 * A mouse drag leaves the row where it stops.
 */
@Composable
internal fun ShelfRow(
    contentPadding: PaddingValues,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    val snap = rememberSnapFlingBehavior(state, SnapPosition.Start)
    val fling = remember(snap) { TouchSnapFling(snap) }
    LazyRow(
        modifier = modifier.tvSnapScroll(state, Orientation.Horizontal).shelfInput(state, fling),
        state = state,
        contentPadding = contentPadding,
        horizontalArrangement = horizontalArrangement,
        flingBehavior = fling,
        content = content,
    )
}

/**
 * A finger or pen flings straight into a snap. Compose also flings at the end of a wheel burst or pan, but more
 * deltas may still follow, so [shelfInput] waits for quiet before calling [settle] for those.
 */
private class TouchSnapFling(private val snap: FlingBehavior) : FlingBehavior {
    /** Whether the last input to reach the row was a finger's or a pen's, so the fling ending it may snap. */
    var touch = false

    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float =
        if (touch) with(snap) { performFling(initialVelocity) } else 0f

    /** With no velocity to carry the row forward, the same snap layout picks the closest card in either direction. */
    suspend fun settle(state: LazyListState) {
        // Compose may still own the scroll while it finishes processing the last wheel delta.
        snapshotFlow { state.isScrollInProgress }.first { !it }
        state.scroll { with(snap) { performFling(0f) } }
    }
}

/**
 * Observes input before the row consumes it. A pan has no timer while the fingers rest. Nucleus ends a pan before
 * delivering a wheel event, so a fresh wheel stream can settle even if the row missed that end. Each new input
 * cancels both the wait and any snap it started. A purely vertical scroll belongs to the page around the shelf.
 */
private fun Modifier.shelfInput(state: LazyListState, fling: TouchSnapFling): Modifier = pointerInput(state, fling) {
    coroutineScope {
        var settling: Job? = null
        var sideways = false
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                when (event.type) {
                    PointerEventType.Press -> {
                        fling.touch = event.changes.any { it.type.touchLike() }
                        sideways = false
                    }

                    PointerEventType.PanStart, PointerEventType.PanMove, PointerEventType.PanEnd -> {
                        fling.touch = false
                        sideways = sideways || event.changes.any { it.panOffset.x != 0f }
                    }

                    PointerEventType.Scroll -> {
                        fling.touch = false
                        sideways = sideways || event.changes.any { it.scrollDelta.x != 0f }
                    }

                    else -> continue
                }
                settling?.cancel()
                if (sideways && (event.type == PointerEventType.Scroll || event.type == PointerEventType.PanEnd)) {
                    settling = launch {
                        delay(SHELF_IDLE_MS)
                        sideways = false
                        fling.settle(state)
                    }
                }
            }
        }
    }
}

/** Twice Compose's longest wheel animation leaves room for gaps between smoothed ticks and momentum events. */
private const val SHELF_IDLE_MS = 200L

private fun PointerType.touchLike() = this == PointerType.Touch || this == PointerType.Stylus
