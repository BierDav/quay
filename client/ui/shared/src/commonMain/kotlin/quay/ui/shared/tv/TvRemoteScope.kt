package quay.ui.shared.tv

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusTargetModifierNode
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.getFocusedRect
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The ring around the focused item: its width, its gap to the item, and the dark halo that keeps it visible. */
private val RING_WIDTH = 3.dp
private val RING_GAP = 4.dp
private val RING_HALO = 2.dp
private val RING_CORNER = 14.dp

/** How far the ring reaches past the item it goes around. */
internal val RingReach = RING_GAP + RING_WIDTH + RING_HALO

/**
 * Items at most this tall or wide get a fully round ring (pills, round icon buttons); bigger ones rounded corners. An
 * item with another shape says so with [tvRingShape].
 */
private val ROUND_RING_MAX = 64.dp

/** A focused item that covers this much of the screen both ways (the player's video) gets no ring. */
private const val FULL_SCREEN_SHARE = 0.99f

/**
 * After a key press the ring follows focus every frame until it has held still for [SETTLE_FRAMES] frames, for at
 * most [AWAKE_FRAMES] (a second at 60 Hz); otherwise it looks every [IDLE_LOOK_MS]. Each frame it asks for is a frame
 * the TV draws whole, so it asks for no more than it needs.
 */
private const val SETTLE_FRAMES = 6
private const val AWAKE_FRAMES = 60
private const val IDLE_LOOK_MS = 500L

/** How briskly the ring travels to the next item. */
private const val RING_SPRING = Spring.StiffnessMediumLow

/**
 * What [TvSnapScrolling] gives the scrolling containers under it: they don't scroll to the focused item themselves.
 * Compose would glide them there on a spring of a few dozen frames, each of which a TV's web engine draws the whole
 * screen for; [tvSnapScroll] moves them there at once instead.
 */
internal object TvNoFocusScroll : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

/**
 * Runs [content] as a TV app driven by [remote]: the D-pad moves focus between whatever the screens make focusable,
 * a ring shows from across the room which item has it, and OK presses it. The remote's Back goes back one step
 * (closing the player, a page, then returning to Home) and calls [onExit] once there is nowhere left to go back to.
 * Something always holds focus, so the remote never presses keys into nothing: when the focused item goes away,
 * focus returns to the screen's first item. While not [active] (a player docked in a corner of the TV's pages, say),
 * it neither takes focus nor answers Back, and leaves both to the screens around it.
 */
@Composable
fun TvRemoteScope(
    remote: TvRemote,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    content: @Composable () -> Unit,
) {
    val owner = rememberNavigationEventDispatcherOwner(enabled = active)
    val input = remember { TvBackInput() }
    DisposableEffect(owner, input) {
        val dispatcher = owner.navigationEventDispatcher
        dispatcher.addInput(input)
        onDispose { dispatcher.removeInput(input) }
    }
    val exit by rememberUpdatedState(onExit)
    DisposableEffect(remote, input) {
        remote.onBack = { if (!input.back()) exit() }
        onDispose { remote.onBack = null }
    }
    CompositionLocalProvider(
        LocalNavigationEventDispatcherOwner provides owner,
        LocalTvMode provides true,
        LocalTvRemote provides remote,
    ) {
        TvSnapScrolling { TvFocusRoot(active, modifier, content) }
    }
}

/**
 * What the TV's focus root shares with the pages under it: how many keys the remote has pressed, so a page still
 * placing focus can tell the remote moved it, and how the page on top gives focus back to the item it last had (after
 * the player over it closed, say) when focus fell out of the app.
 */
internal class TvFocusHost {
    var keyPresses = 0

    /** How many focused items show focus themselves ([tvShowsOwnFocus]): while any does, the ring stays off. */
    var ownFocus = 0

    /**
     * Tells the ring [ownFocus] changed, so it looks again at once even when no key moved focus (Back, a panel
     * closing).
     */
    var onOwnFocusChanged: (() -> Unit)? = null

    /** What the ring goes around while the item it belongs to has focus ([tvRingAround]), instead of that item. */
    var ringFrame: TvRingFrame? = null
    var restorePage: (() -> Boolean)? = null
    var verticalFirst: ((KeyEvent) -> Boolean)? = null
}

/**
 * Lets a screen act on the remote's Up and Down before they move focus, such as the player handing focus from the
 * video to its play button: [onKey] returns true when it took the key. Without it the TV's focus root moves focus on
 * Up and Down before anything under focus sees them, so they leave a text field too. Nothing off a TV.
 */
@Composable
fun TvVerticalKeys(onKey: (KeyEvent) -> Boolean) {
    val host = LocalTvFocusHost.current ?: return
    val latest by rememberUpdatedState(onKey)
    DisposableEffect(host) {
        val handler: (KeyEvent) -> Boolean = { latest(it) }
        host.verticalFirst = handler
        onDispose { if (host.verticalFirst === handler) host.verticalFirst = null }
    }
}

/**
 * Marks an item that shows focus itself, such as the player's glass controls, whose container fills: while it has
 * focus on a TV, the remote's ring stays off it. Put it before the item's focus target (its `clickable`, say). Nothing
 * off a TV.
 */
@Composable
fun Modifier.tvShowsOwnFocus(): Modifier {
    val host = LocalTvFocusHost.current ?: return this
    var focused by remember { mutableStateOf(false) }
    if (focused) {
        DisposableEffect(host) {
            host.ownFocus++
            host.onOwnFocusChanged?.invoke()
            onDispose {
                host.ownFocus--
                host.onOwnFocusChanged?.invoke()
            }
        }
    }
    return onFocusChanged { focused = it.isFocused }
}

@Suppress("CompositionLocalAllowlist") // Pages on a TV and the focus root above them coordinate who takes focus.
internal val LocalTvFocusHost = staticCompositionLocalOf<TvFocusHost?> { null }

/** Back from the remote, sent to the screens' back handlers while any of them can go back. */
internal class TvBackInput : NavigationEventInput() {
    private var canGoBack = false

    override fun onHasEnabledHandlersChanged(hasEnabledHandlers: Boolean) {
        canGoBack = hasEnabledHandlers
    }

    /** Goes back one step; false when no screen can, at the app's root. */
    fun back(): Boolean {
        if (!canGoBack) return false
        dispatchOnBackCompleted()
        return true
    }
}

@Composable
private fun TvFocusRoot(active: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val focusManager = LocalFocusManager.current
    val root = remember { FocusRequester() }
    val focus = remember { TvRootFocus() }
    val host = remember { TvFocusHost() }
    val ring = remember(host) {
        FocusRing(host).also { ring ->
            host.onOwnFocusChanged =
                { ring.wake(glide = false) }
        }
    }
    // Nothing focused: keys from the remote would reach no screen. The root takes focus and passes it on.
    LaunchedEffect(focus, active) {
        if (!active) return@LaunchedEffect
        snapshotFlow { focus.within }.collect { within ->
            if (!within) {
                withFrameNanos {}
                // A page may have given focus to one of its items meanwhile.
                if (!focus.within) runCatching { root.requestFocus() }
            }
        }
    }
    LaunchedEffect(focus) {
        snapshotFlow { focus.onRoot }.collect { onRoot ->
            if (onRoot) {
                withFrameNanos {}
                if (focus.onRoot && host.restorePage?.invoke() != true) focusManager.moveFocus(FocusDirection.Enter)
            }
        }
    }
    LaunchedEffect(ring) { ring.follow() }
    Box(
        modifier
            .fillMaxSize()
            .onFocusChanged {
                focus.within = it.hasFocus
                focus.onRoot = it.isFocused
                ring.onRoot = it.isFocused
                ring.wake(glide = false)
            }
            .focusRequester(root)
            .then(FocusRingTargetElement(ring))
            // Up and down leave a text field too, as on Android TV; left and right stay with the field's cursor
            // and the player's seeking first, and move focus only when nothing under focus takes them.
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    host.keyPresses++
                    ring.wake(glide = true)
                }
                event.isVertical() &&
                    (host.verticalFirst?.invoke(event) == true || focusManager.moveFocus(event.direction()))
            }
            .onKeyEvent { event -> event.isHorizontal() && focusManager.moveFocus(event.direction()) },
    ) {
        CompositionLocalProvider(LocalTvFocusHost provides host) { content() }
        Box(Modifier.matchParentSize().graphicsLayer().drawBehind { ring.draw(this) })
    }
}

@Stable
private class TvRootFocus {
    var within by mutableStateOf(true)
    var onRoot by mutableStateOf(false)
}

private fun KeyEvent.isVertical(): Boolean =
    type == KeyEventType.KeyDown && (key == Key.DirectionUp || key == Key.DirectionDown)

private fun KeyEvent.isHorizontal(): Boolean =
    type == KeyEventType.KeyDown && (key == Key.DirectionLeft || key == Key.DirectionRight)

private fun KeyEvent.direction(): FocusDirection = when (key) {
    Key.DirectionUp -> FocusDirection.Up
    Key.DirectionDown -> FocusDirection.Down
    Key.DirectionLeft -> FocusDirection.Left
    else -> FocusDirection.Right
}

/** The root's focus target, which also tells [FocusRing] where the focused item is. */
private class FocusRingTargetElement(private val ring: FocusRing) : ModifierNodeElement<FocusRingTargetNode>() {
    override fun create() = FocusRingTargetNode(ring)

    override fun update(node: FocusRingTargetNode) = node.connect(ring)

    override fun equals(other: Any?) = other is FocusRingTargetElement && other.ring === ring

    override fun hashCode() = ring.hashCode()
}

private class FocusRingTargetNode(private var ring: FocusRing) : DelegatingNode() {
    private val target = delegate(FocusTargetModifierNode())

    fun connect(to: FocusRing) {
        if (to !== ring) ring.focusedRect = { null }
        ring = to
        if (isAttached) link()
    }

    override fun onAttach() = link()

    private fun link() {
        ring.focusedRect = { target.getFocusedRect() }
        ring.boundsOf = { requireLayoutCoordinates().localBoundingBoxOf(it, clipBounds = false) }
        ring.size = { requireLayoutCoordinates().size.toSize() }
        ring.density = { requireDensity() }
    }

    override fun onDetach() {
        ring.focusedRect = { null }
    }
}

/** Where the ring goes: around [rect], whose own corners have the radius [corner]. */
private data class RingPlace(val rect: Rect, val corner: Float)

/**
 * The ring around the focused item, drawn over everything at the root, so every focusable item of the shared screens
 * shows focus the same way without drawing it itself; none while the item shows focus itself ([tvShowsOwnFocus]).
 * Compose doesn't say when the focused item moves, so the ring looks every frame after each key press until focus has
 * come to rest (gliding from item to item as the remote moves it), and twice a second otherwise.
 */
@Stable
private class FocusRing(private val host: TvFocusHost) {
    var focusedRect: () -> Rect? = { null }
    var boundsOf: (LayoutCoordinates) -> Rect = { Rect.Zero }
    var size: () -> Size = { Size.Zero }
    var density: () -> Density = { Density(1f) }
    var onRoot = false
    private val wakes = Channel<Boolean>(Channel.CONFLATED)
    private val bounds = Animatable(Rect.Zero, Rect.VectorConverter)
    private val corner = Animatable(0f)
    private var shown by mutableStateOf(false)

    /** Something may have moved focus; [glide] when it was the remote, so the ring travels to the next item. */
    fun wake(glide: Boolean) {
        wakes.trySend(glide)
    }

    suspend fun follow() = coroutineScope {
        var target: RingPlace? = null
        var glide = false
        var travel: Job? = null
        while (true) {
            var frames = 0
            var still = 0
            while (frames < AWAKE_FRAMES && (still < SETTLE_FRAMES || travel?.isActive == true)) {
                frames++
                still++
                val next = withFrameNanos { measure() }
                wakes.tryReceive().getOrNull()?.let {
                    glide = glide || it
                    still = 0
                }
                if (next != target) {
                    still = 0
                    target = next
                    travel?.cancel()
                    travel = null
                    when {
                        next == null -> shown = false

                        shown && glide -> travel = launch {
                            launch { corner.animateTo(next.corner, spring(stiffness = RING_SPRING)) }
                            bounds.animateTo(next.rect, spring(stiffness = RING_SPRING))
                        }

                        else -> {
                            corner.snapTo(next.corner)
                            bounds.snapTo(next.rect)
                            shown = true
                        }
                    }
                }
            }
            glide = withTimeoutOrNull(IDLE_LOOK_MS) { wakes.receive() } ?: false
        }
    }

    private fun measure(): RingPlace? {
        if (onRoot || host.ownFocus > 0) return null
        val item = focusedRect() ?: return null
        if (item.isEmpty || item.covers(size())) return null
        val frame = host.ringFrame
        val around = frame?.coordinates?.takeIf { it.isAttached }?.let { boundsOf(it) }
        return with(density()) {
            if (frame == null || around == null) {
                val round = minOf(item.width, item.height) <= ROUND_RING_MAX.toPx()
                RingPlace(item, cornerOf(item, if (round) Dp.Infinity else RING_CORNER))
            } else {
                val x = frame.horizontalPadding.toPx()
                val y = frame.verticalPadding.toPx()
                val padded = Rect(around.left - x, around.top - y, around.right + x, around.bottom + y)
                RingPlace(padded, cornerOf(padded, frame.corner))
            }
        }
    }

    fun draw(scope: DrawScope) = with(scope) {
        if (shown) drawRing(bounds.value, corner.value)
    }
}

/** [corner] in pixels, but never more than makes the shorter side of [rect] a half circle. */
private fun Density.cornerOf(rect: Rect, corner: Dp): Float = minOf(corner.toPx(), minOf(rect.width, rect.height) / 2)

/** The ring around [rect], [RING_GAP] away on every side and around its corners, which have the radius [corner]. */
private fun DrawScope.drawRing(rect: Rect, corner: Float) {
    val width = RING_WIDTH.toPx()
    val halo = RING_HALO.toPx()
    val out = RING_GAP.toPx() + width / 2
    // Never past the screen's edge: an item as wide as the screen gets it inside. Whatever scrolls leaves room for it
    // ([tvSnapScroll]).
    val edge = width / 2 + halo
    val screen = Rect(edge, edge, size.width - edge, size.height - edge)
    val ring = rect.inflate(out).intersect(screen)
    val radius = CornerRadius(corner + out)
    // The halo runs along both sides of the white line, so the ring reads on bright artwork and dark pages alike.
    drawRoundRect(Color.Black.copy(alpha = 0.55f), ring.topLeft, ring.size, radius, Stroke(width + 2 * halo))
    drawRoundRect(Color.White, ring.topLeft, ring.size, radius, Stroke(width))
}

private fun Rect.covers(screen: Size): Boolean =
    width >= screen.width * FULL_SCREEN_SHARE && height >= screen.height * FULL_SCREEN_SHARE
