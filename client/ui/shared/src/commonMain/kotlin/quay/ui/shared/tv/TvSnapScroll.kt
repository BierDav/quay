package quay.ui.shared.tv

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.launch
import quay.ui.shared.pagePadding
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

/** What a focused item keeps free around it in a scrolling container: the remote's ring, and a gap past that. */
val TvFocusRoom: Dp = RingReach + 7.dp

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
 * to: as little as shows it with [room] to the container's edges, without Compose's glide. The room is for the ring,
 * which would otherwise be cut off at the screen's edge or lie under what covers the container's: a page that runs
 * under a header or past the TV's safe area asks for more ([pageFocusRoom]). At the content's ends there is only as
 * much as its padding leaves. Goes on the container just before its scrolling ([state]'s `verticalScroll`, or a lazy
 * list's own modifier). Elsewhere it leaves scrolling to Compose.
 */
fun Modifier.tvSnapScroll(
    state: ScrollableState,
    orientation: Orientation,
    room: PaddingValues = PaddingValues(TvFocusRoom),
): Modifier = this then TvSnapScrollElement(state, orientation, room)

/**
 * The room for [tvSnapScroll] in a page that scrolls from one edge of the screen to the other: past the safe area and,
 * at the top, past a [header] over the page.
 */
@Composable
internal fun pageFocusRoom(header: Dp = 0.dp): PaddingValues {
    val page = pagePadding()
    return PaddingValues(
        top = page.calculateTopPadding() + header + TvFocusRoom,
        bottom = page.calculateBottomPadding() + TvFocusRoom,
    )
}

/**
 * Asks the containers around this one to show all of it when the remote moves focus to an item inside, instead of
 * only that item: a row of cards shows with its title.
 */
fun Modifier.tvShowWhole(): Modifier = this then TvShowWholeElement

/**
 * Marks what a page begins with when the remote can't get to the top of that, such as a big picture over its button:
 * when Up leads to an item in here, the page goes back to its very beginning, as long as the item shows there too.
 * [tvSnapScroll] alone would leave the page where the item has just come into view, and no key would lead further up.
 * Only Up does this: a page that opens somewhere further down, or that focus returns to, stays there until Up, which
 * then leads to the top also when nothing above the item takes focus. An item that doesn't scroll but lies over the
 * page's top, such as a Back button, has the page [under] it. Nothing off a TV.
 */
@Composable
internal fun Modifier.tvPageTop(under: LazyListState? = null): Modifier {
    val host = LocalTvFocusHost.current ?: return this
    return this then TvPageTopElement(host, under)
}

private data class TvPageTopElement(private val host: TvFocusHost, private val under: LazyListState?) :
    ModifierNodeElement<TvPageTopNode>() {
    override fun create() = TvPageTopNode(host, under)

    override fun update(node: TvPageTopNode) {
        node.host = host
        node.under = under
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvPageTop"
    }
}

private class TvPageTopNode(var host: TvFocusHost, var under: LazyListState?) :
    Modifier.Node(),
    BringIntoViewModifierNode,
    FocusEventModifierNode {
    /** Shows the item that has focus in here once more, as it asked for when it got it. */
    private var showFocused: (suspend () -> Unit)? = null
    private val showTop: () -> Unit = { coroutineScope.launch { under?.scrollToItem(0) ?: showFocused?.invoke() } }

    override fun onFocusEvent(focusState: FocusState) {
        if (focusState.hasFocus) host.showPageTop = showTop else leave()
    }

    override fun onDetach() = leave()

    private fun leave() {
        if (host.showPageTop === showTop) host.showPageTop = null
    }

    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        showFocused = { show(childCoordinates, boundsProvider) }
        show(childCoordinates, boundsProvider)
    }

    private suspend fun show(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
        if (!isAttached) return
        val child = boundsProvider() ?: return
        if (!childCoordinates.isAttached) return
        val item = Rect(requireLayoutCoordinates().localPositionOf(childCoordinates, child.topLeft), child.size)
        val fromTop = Rect(item.left, 0f, item.right, item.bottom)
        val page = findNearestAncestor(TvSnapScrollKey) as? TvSnapScrollNode
        val shown = if (host.goesUp && page?.fits(fromTop.height) == true) fromTop else item
        bringIntoView { shown }
    }
}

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

private class TvSnapScrollElement(
    private val state: ScrollableState,
    private val orientation: Orientation,
    private val room: PaddingValues,
) : ModifierNodeElement<TvSnapScrollNode>() {
    override fun create() = TvSnapScrollNode(state, orientation, room)

    override fun update(node: TvSnapScrollNode) {
        node.state = state
        node.orientation = orientation
        node.room = room
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "tvSnapScroll"
        properties["orientation"] = orientation
        properties["room"] = room
    }

    override fun equals(other: Any?) = other is TvSnapScrollElement && other.state === state &&
        other.orientation == orientation && other.room == room

    override fun hashCode() = 31 * (31 * state.hashCode() + orientation.hashCode()) + room.hashCode()
}

/** Finds the [TvSnapScrollNode] around a node. */
private object TvSnapScrollKey

private class TvSnapScrollNode(var state: ScrollableState, var orientation: Orientation, var room: PaddingValues) :
    Modifier.Node(),
    BringIntoViewModifierNode,
    CompositionLocalConsumerModifierNode,
    TraversableNode {
    override val traverseKey: Any get() = TvSnapScrollKey

    /** Whether the first [height] pixels of what scrolls here, up and down, show at once with the room under them. */
    fun fits(height: Float): Boolean = isAttached && orientation == Orientation.Vertical &&
        height + with(currentValueOf(LocalDensity)) { room.calculateBottomPadding().toPx() } <=
        requireLayoutCoordinates().size.height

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

    private fun snapDistance(item: Rect, own: LayoutCoordinates, rtl: Boolean): Float =
        with(currentValueOf(LocalDensity)) {
            if (orientation == Orientation.Vertical) {
                val before = room.calculateTopPadding().toPx()
                val after = room.calculateBottomPadding().toPx()
                scrollDistance(item.top, item.height, own.size.height.toFloat(), before, after)
            } else {
                val start = if (rtl) own.size.width - item.right else item.left
                val list = state as? LazyListState
                if (list != null) return@with start - list.layoutInfo.beforeContentPadding
                val direction = currentValueOf(LocalLayoutDirection)
                val before = room.calculateStartPadding(direction).toPx()
                val after = room.calculateEndPadding(direction).toPx()
                scrollDistance(start, item.width, own.size.width.toFloat(), before, after)
            }
        }
}

/**
 * How far to scroll to show an item at [offset] of [size] in a container of [containerSize], with room [before] and
 * [after] it: nothing when it shows whole with that room, or overflows both edges; otherwise to the nearer edge.
 * Without room it is Compose's own rule for focus. An item too big for all of the room shares what there is.
 */
internal fun scrollDistance(
    offset: Float,
    size: Float,
    containerSize: Float,
    before: Float = 0f,
    after: Float = 0f,
): Float {
    val free = (containerSize - size).coerceAtLeast(0f)
    val share = if (before + after > free) free / (before + after) else 1f
    val leading = offset - before * share
    val trailing = offset + size + after * share
    return when {
        leading >= 0f && trailing <= containerSize -> 0f
        leading < 0f && trailing > containerSize -> 0f
        abs(leading) < abs(trailing - containerSize) -> leading
        else -> trailing - containerSize
    }
}
