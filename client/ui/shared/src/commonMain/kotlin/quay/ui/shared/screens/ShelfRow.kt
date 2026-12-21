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
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import quay.ui.shared.tv.tvSnapScroll

/**
 * A horizontal shelf of cards that, flung by a finger, comes to rest with a card at its start: right at the
 * [contentPadding]'s start, so the first card in view lines up with the page's margin and the row's title above it.
 * A mouse wheel, a touchpad or a mouse drag moves it freely instead, and it stops where they leave it.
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
        modifier = modifier.tvSnapScroll(state, Orientation.Horizontal).lastPointer(fling),
        state = state,
        contentPadding = contentPadding,
        horizontalArrangement = horizontalArrangement,
        flingBehavior = fling,
        content = content,
    )
}

/**
 * Snaps with [snap] only after a finger (or a pen) moved the row. Compose ends a mouse wheel's or a touchpad's scroll
 * with a fling too, and would snap it: there the row stays where the wheel or touchpad left it, which already carries
 * the platform's own momentum.
 */
private class TouchSnapFling(private val snap: FlingBehavior) : FlingBehavior {
    /** Whether the last input to reach the row was a finger's or a pen's, so the fling ending it may snap. */
    var touch = false

    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float =
        if (touch) with(snap) { performFling(initialVelocity) } else 0f
}

/** Tells [fling] which kind of input reached the row last: a press by a finger or a pen, or anything else. */
private fun Modifier.lastPointer(fling: TouchSnapFling): Modifier = pointerInput(fling) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            when (event.type) {
                PointerEventType.Press -> fling.touch = event.changes.any { it.type.touchLike() }
                PointerEventType.Scroll, PointerEventType.PanStart -> fling.touch = false
            }
        }
    }
}

private fun PointerType.touchLike() = this == PointerType.Touch || this == PointerType.Stylus
