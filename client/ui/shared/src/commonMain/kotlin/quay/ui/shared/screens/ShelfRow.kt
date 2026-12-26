package quay.ui.shared.screens

import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.ui.shared.tv.LocalTvFocusMemory
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TvLazyRow
import quay.ui.shared.tv.tvRememberFocus

/**
 * A horizontal shelf of cards that, flung by a finger or a touchpad, comes to rest with a card at its start: right at
 * the [contentPadding]'s start, so the first card in view lines up with the page's margin and the row's title above it.
 * A wheel moves it freely until scrolling settles, then the nearest card lines up at the same margin. At its very end
 * the row stays put instead, with the last card in full view. A mouse drag leaves the row where it stops. [newestFirst]
 * is for a row that new cards join at its start ([tvStaysAtStart]). A TV's remote comes back into a row that
 * [remembersCard] on the card it left, and into any other on the card nearest to where it was.
 */
@Composable
internal fun ShelfRow(
    contentPadding: PaddingValues,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    newestFirst: Boolean = false,
    remembersCard: Boolean = false,
    content: LazyListScope.() -> Unit,
) {
    if (LocalTvMode.current) {
        val shelf = modifier
            .then(if (newestFirst) Modifier.tvStaysAtStart(state) else Modifier)
            .then(if (remembersCard) Modifier.focusRestorer() else Modifier)
        TvLazyRow(state, contentPadding, horizontalArrangement, shelf, content)
        return
    }
    val density = LocalDensity.current
    val layout = remember(state, density) { ShelfSnapLayout(state, with(density) { MinFlingVelocity.toPx() }) }
    val snap = rememberSnapFlingBehavior(layout)
    val fling = remember(snap, layout) { ShelfFling(snap, layout) }
    LazyRow(
        modifier = modifier.shelfInput(state, fling),
        state = state,
        contentPadding = contentPadding,
        horizontalArrangement = horizontalArrangement,
        flingBehavior = fling,
        content = content,
    )
}

/**
 * On a TV, keeps a row that is at its start there when cards join it before the first one, such as titles that have
 * just synced. Compose keeps the card that was the first in its place, with the new ones out of sight, and a remote has
 * no reason to look for them there. The card the remote is on stays where it is, though, also while the remote is in
 * the rail or on another page, from where it comes back to that card ([tvRememberFocus]). Nothing off a TV.
 */
@Composable
private fun Modifier.tvStaysAtStart(state: LazyListState): Modifier {
    if (!LocalTvMode.current) return this
    val memory = LocalTvFocusMemory.current
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(state, memory) {
        // A row that was scrolled comes back where it was.
        var stays = state.isAtStart()
        var card: FocusRequester? = null
        snapshotFlow {
            if (focused) card = memory?.last
            val returns = memory != null && !memory.holdsFocus && card != null && memory.last === card
            state.isAtStart() to (focused || returns || state.isScrollInProgress)
        }.collect { (atStart, moved) ->
            if (atStart || moved) {
                stays = atStart
            } else if (stays) {
                state.requestScrollToItem(0)
            }
        }
    }
    return onFocusChanged { focused = it.hasFocus }
}

private fun LazyListState.isAtStart() = firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0

/** Lines cards up at the row's start, except at the row's very end, where that would pull the last card out of view. */
private class ShelfSnapLayout(
    private val state: LazyListState,
    private val minFlingVelocity: Float,
    private val cards: SnapLayoutInfoProvider = SnapLayoutInfoProvider(state, SnapPosition.Start),
) : SnapLayoutInfoProvider by cards {
    /** The speed the current fling still had as it ran into either end of the row; the snap itself would drop it. */
    var edgeVelocity = 0f

    override fun calculateSnapOffset(velocity: Float): Float {
        val atEdge = if (velocity < 0f) !state.canScrollBackward else !state.canScrollForward
        if (atEdge) edgeVelocity = velocity
        // Fingers easing off a stretched end move backward too, but too slowly to leave it.
        val rests = !state.canScrollForward && velocity > -minFlingVelocity
        return if (atEdge || rests) {
            0f
        } else {
            cards.calculateSnapOffset(velocity)
        }
    }
}

/**
 * A finger, pen or touchpad pan flings straight into a snap. Compose also flings at the end of a wheel burst, but more
 * deltas may still follow, so [shelfInput] waits for quiet before calling [settle] for those.
 */
private class ShelfFling(private val snap: FlingBehavior, private val layout: ShelfSnapLayout) : FlingBehavior {
    /** Whether the last input to reach the row was a finger, a pen or a sideways pan, so the fling ending it snaps. */
    var snaps = false

    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        if (!snaps) return 0f
        layout.edgeVelocity = 0f
        val left = with(snap) { performFling(initialVelocity) }
        // What an end of the row cut short is left to the overscroll.
        return if (layout.edgeVelocity != 0f) layout.edgeVelocity else left
    }

    /** With no velocity to carry the row forward, the same snap layout picks the closest card in either direction. */
    suspend fun settle(state: LazyListState) {
        // Compose may still own the scroll while it finishes processing the last wheel delta.
        snapshotFlow { state.isScrollInProgress }.first { !it }
        state.scroll { with(snap) { performFling(0f) } }
    }
}

/**
 * Observes input before the row consumes it. Compose flings a pan itself once the fingers lift, at their speed. A wheel
 * has no such end, so the row settles when it has been quiet for a while; each new input cancels both the wait and any
 * snap it started. A purely vertical scroll belongs to the page around the shelf.
 */
private fun Modifier.shelfInput(state: LazyListState, fling: ShelfFling): Modifier = pointerInput(state, fling) {
    coroutineScope {
        var settling: Job? = null
        var sideways = false
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                when (event.type) {
                    PointerEventType.Press -> {
                        fling.snaps = event.changes.any { it.type.touchLike() }
                        sideways = false
                    }

                    PointerEventType.PanStart, PointerEventType.PanMove, PointerEventType.PanEnd -> {
                        sideways = sideways || event.changes.any { it.panOffset.x != 0f }
                        if (sideways) fling.snaps = true
                        if (event.type == PointerEventType.PanEnd) sideways = false
                    }

                    PointerEventType.Scroll -> {
                        fling.snaps = false
                        sideways = sideways || event.changes.any { it.scrollDelta.x != 0f }
                    }

                    else -> continue
                }
                settling?.cancel()
                if (sideways && event.type == PointerEventType.Scroll) {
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

/** Compose's own threshold between a fling to the next card and one that settles on the closest. */
private val MinFlingVelocity = 400.dp

/** Twice Compose's longest wheel animation leaves room for gaps between smoothed ticks and momentum events. */
private const val SHELF_IDLE_MS = 200L

private fun PointerType.touchLike() = this == PointerType.Touch || this == PointerType.Stylus
