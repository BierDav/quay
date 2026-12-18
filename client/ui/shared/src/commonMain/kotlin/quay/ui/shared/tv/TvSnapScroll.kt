package quay.ui.shared.tv

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView
import kotlin.math.abs

/**
 * On a TV, scrolls this container at once, in one frame, to show the item the remote moves focus to: as little as
 * shows it, as Compose would, without the glide. Goes on the container just before its scrolling ([state]'s
 * `verticalScroll`, or a lazy list's own modifier). Off a TV it leaves scrolling to Compose.
 */
fun Modifier.tvSnapScroll(state: ScrollableState, orientation: Orientation): Modifier =
    this then TvSnapScrollElement(state, orientation)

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
        val distance = if (currentValueOf(LocalTvMode)) snapDistance(local, own) else 0f
        val scrolled = if (distance != 0f) state.scrollBy(distance) else 0f
        // Then the containers around this one, with the item where this one has just moved it.
        val shift = if (orientation == Orientation.Vertical) Offset(0f, -scrolled) else Offset(-scrolled, 0f)
        val shifted = local.translate(shift)
        bringIntoView { shifted }
    }

    private fun snapDistance(item: Rect, own: LayoutCoordinates): Float = if (orientation == Orientation.Vertical) {
        scrollDistance(item.top, item.height, own.size.height.toFloat())
    } else {
        scrollDistance(item.left, item.width, own.size.width.toFloat())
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
