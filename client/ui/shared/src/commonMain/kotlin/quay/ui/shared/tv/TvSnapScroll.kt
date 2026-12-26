package quay.ui.shared.tv

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import kotlin.math.abs

/**
 * Turns off Compose's own scrolling to the focused item under [content], so the containers there that have
 * [tvSnapScroll] jump to it instead. Compose glides there on a spring of a few dozen frames, on Android TV keeping
 * the focused item 30% from the edge, so every press scrolls; on a TV's slow chip each of those frames lays out
 * and draws the rows again. [TvRemoteScope] sets it up for the web app's TV mode.
 */
@OptIn(ExperimentalFoundationApi::class) // LocalBringIntoViewSpec
@Composable
fun TvSnapScrolling(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalBringIntoViewSpec provides TvNoFocusScroll, content = content)
}

/**
 * A TV shelf keeps the focused card at the start margin. The empty space after the last card lets even a short
 * row scroll that far. The cards still take focus themselves, so OK, Back and the next row know which one it is.
 */
@Composable
fun TvLazyRow(
    state: LazyListState,
    contentPadding: PaddingValues,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    TvSnapScrolling {
        LazyRow(
            state = state,
            modifier = modifier.tvSnapScroll(state, Orientation.Horizontal),
            contentPadding = contentPadding,
            horizontalArrangement = horizontalArrangement,
        ) {
            content()
            item { Spacer(Modifier.fillParentMaxWidth()) }
        }
    }
}

/**
 * Under [TvSnapScrolling], scrolls this container at once, in one frame, to show the item the remote moves focus
 * to: as little as shows it, as Compose would, without the glide. Goes on the container just before its scrolling
 * ([state]'s `verticalScroll`, or a lazy list's own modifier). Elsewhere it leaves scrolling to Compose.
 */
fun Modifier.tvSnapScroll(state: ScrollableState, orientation: Orientation): Modifier =
    this then TvSnapScrollElement(state, orientation)

/**
 * Asks the containers around this one to show all of it when the remote moves focus to an item inside, instead of
 * only that item: a row of cards shows with its title.
 */
fun Modifier.tvShowWhole(): Modifier = this then TvShowWholeElement

private object TvShowWholeElement : ModifierNodeElement<TvShowWholeNode>() {
    override fun create() = TvShowWholeNode()

    override fun update(node: TvShowWholeNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "tvShowWhole"
    }

    override fun equals(other: Any?) = other === this

    override fun hashCode() = "tvShowWhole".hashCode()
}

private class TvShowWholeNode :
    Modifier.Node(),
    BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        if (!isAttached) return
        val size = requireLayoutCoordinates().size.toSize()
        bringIntoView { Rect(Offset.Zero, size) }
    }
}

private class TvSnapScrollElement(private val state: ScrollableState, private val orientation: Orientation) :
    ModifierNodeElement<TvSnapScrollNode>() {
    override fun create() = TvSnapScrollNode(state, orientation)

    override fun update(node: TvSnapScrollNode) {
        node.state = state
        node.orientation = orientation
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvSnapScroll"
        properties["orientation"] = orientation
    }

    override fun equals(other: Any?) =
        other is TvSnapScrollElement && other.state === state && other.orientation == orientation

    override fun hashCode() = 31 * state.hashCode() + orientation.hashCode()
}

private class TvSnapScrollNode(var state: ScrollableState, var orientation: Orientation) :
    Modifier.Node(),
    BringIntoViewModifierNode,
    CompositionLocalConsumerModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        if (!isAttached) return
        val own = requireLayoutCoordinates()
        val child = boundsProvider() ?: return
        if (!childCoordinates.isAttached) return
        val local = Rect(own.localPositionOf(childCoordinates, child.topLeft), child.size)
        val rtl = orientation == Orientation.Horizontal && currentValueOf(LocalLayoutDirection) == LayoutDirection.Rtl
        val distance = if (snaps()) snapDistance(local, own, rtl) else 0f
        val scrolled = if (distance != 0f) state.scrollBy(distance) else 0f
        // Then the containers around this one, with the item where this one has just moved it.
        val shift = when {
            orientation == Orientation.Vertical -> Offset(0f, -scrolled)
            rtl -> Offset(scrolled, 0f)
            else -> Offset(-scrolled, 0f)
        }
        val shifted = local.translate(shift)
        bringIntoView { shifted }
    }

    @OptIn(ExperimentalFoundationApi::class)
    private fun snaps() = currentValueOf(LocalBringIntoViewSpec) === TvNoFocusScroll

    private fun snapDistance(item: Rect, own: LayoutCoordinates, rtl: Boolean): Float {
        if (orientation == Orientation.Vertical) return scrollDistance(item.top, item.height, own.size.height.toFloat())
        val start = if (rtl) own.size.width - item.right else item.left
        val list = state as? LazyListState ?: return scrollDistance(start, item.width, own.size.width.toFloat())
        return start - list.layoutInfo.beforeContentPadding
    }
}

/**
 * How far to scroll to show an item at [offset] of [size] in a container of [containerSize]: nothing when it shows
 * whole, or overflows both edges; otherwise to the nearer edge. Compose's own rule for focus.
 */
internal fun scrollDistance(offset: Float, size: Float, containerSize: Float): Float {
    val trailing = offset + size
    return when {
        offset >= 0f && trailing <= containerSize -> 0f
        offset < 0f && trailing > containerSize -> 0f
        abs(offset) < abs(trailing - containerSize) -> offset
        else -> trailing - containerSize
    }
}
