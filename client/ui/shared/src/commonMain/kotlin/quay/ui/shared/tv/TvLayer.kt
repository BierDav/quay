package quay.ui.shared.tv

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusTargetModifierNode
import androidx.compose.ui.focus.Focusability
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.type
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Where a menu or a dialog goes that a TV's pages open. It lies in a layer over them, which gets neither the ring of
 * [TvRemoteScope] nor its keys, so [content] puts the modifier it is given on the menu or the dialog: that draws the
 * ring there, instead of the one on the page, and keeps the arrows inside. [tvLayerStart] marks the item to start at.
 * Off a TV the modifier is empty.
 */
@OptIn(ExperimentalFoundationApi::class) // LocalBringIntoViewSpec
@Composable
internal fun TvLayer(content: @Composable (layer: Modifier) -> Unit) {
    val pages = LocalTvFocusHost.current
    val layer = remember { TvFocusHost() }
    CompositionLocalProvider(
        LocalTvFocusHost provides pages?.let { layer },
        // A menu taller than the screen scrolls by itself, not as [tvSnapScroll] does.
        LocalBringIntoViewSpec provides if (pages == null) LocalBringIntoViewSpec.current else TvLayerScroll,
    ) { content(if (pages == null) Modifier else TvLayerElement(pages, layer)) }
}

/** The item of a [TvLayer] that has focus when it opens, while [enabled]. Nothing off a TV. */
@Composable
internal fun Modifier.tvLayerStart(enabled: Boolean = true): Modifier {
    if (!enabled || LocalTvFocusHost.current == null) return this
    val start = remember { FocusRequester() }
    LaunchedEffect(start) {
        withFrameNanos {}
        runCatching { start.requestFocus() }
    }
    return focusRequester(start)
}

/** An item of a menu in a [TvLayer]: as wide as the menu, it has the ring inside. [start] as [tvLayerStart] has it. */
@Composable
internal fun Modifier.tvMenuItem(start: Boolean): Modifier = tvLayerStart(start).tvRingShape(8.dp, padding = -RingReach)

/** Compose's own scrolling to the focused item, which [TvSnapScrolling] turns off. */
private object TvLayerScroll : BringIntoViewSpec

private class TvLayerElement(private val pages: TvFocusHost, private val layer: TvFocusHost) :
    ModifierNodeElement<TvLayerNode>() {
    override fun create() = TvLayerNode(pages, layer)

    override fun update(node: TvLayerNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "tvLayer"
    }

    override fun equals(other: Any?) = other is TvLayerElement && other.pages === pages && other.layer === layer

    override fun hashCode() = 31 * pages.hashCode() + layer.hashCode()
}

private class TvLayerNode(private val pages: TvFocusHost, private val layer: TvFocusHost) :
    DelegatingNode(),
    KeyInputModifierNode,
    DrawModifierNode,
    CompositionLocalConsumerModifierNode {
    private val target = delegate(FocusTargetModifierNode(Focusability.Never))
    private val ring = FocusRing(layer)

    override fun onAttach() {
        ring.watch(target)
        layer.onOwnFocusChanged = { ring.wake(glide = false) }
        coroutineScope.launch { ring.follow() }
        pages.ownFocus++
        pages.onOwnFocusChanged?.invoke()
    }

    override fun onDetach() {
        ring.release()
        pages.ownFocus--
        pages.onOwnFocusChanged?.invoke()
    }

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        val down = event.type == KeyEventType.KeyDown
        if (down) ring.wake(glide = true)
        if (pages.okDown && event.isOk()) {
            // Still the long press that opened the menu, which is no press of the item it starts at.
            pages.okDown = down
            return true
        }
        val arrow = event.isVertical() || event.isHorizontal()
        if (arrow) currentValueOf(LocalFocusManager).moveFocus(event.direction())
        return arrow
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun ContentDrawScope.draw() {
        drawContent()
        ring.draw(this)
    }
}
