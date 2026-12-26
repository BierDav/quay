package quay.ui.shared.tv

import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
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
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.FocusTargetModifierNode
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.LocalFocusManager
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner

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
 * (closing the player, a page, then returning to Home, to its top and to the rail) and calls [onExit] once there is
 * nowhere left to go back to. Something always holds focus, so the remote never presses keys into nothing: when the
 * focused item goes away, focus returns to the screen's first item. While not [active] (a player docked in a corner of
 * the TV's pages, say), it neither takes focus nor answers Back, and leaves both to the screens around it.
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

    /** Whether the remote is on its way up: the last key was Up, and no page has placed focus itself since. */
    var goesUp = false

    /** Shows the page from its top; there while what has focus belongs to that ([tvPageTop]). */
    var showPageTop: (() -> Unit)? = null

    /** How many focused items show focus themselves ([tvShowsOwnFocus]): while any does, the ring stays off. */
    var ownFocus = 0

    /**
     * Tells the ring [ownFocus] changed, so it looks again at once even when no key moved focus (Back, a panel
     * closing).
     */
    var onOwnFocusChanged: (() -> Unit)? = null

    /** What the ring goes around while the item it belongs to has focus ([tvRingAround]), instead of that item. */
    var ringFrame: TvRingFrame? = null

    /** How many pages there are ([TvPageFocus]), the covered ones included. */
    var pages = 0

    /** The rail beside the pages. */
    val rail = TvRail()

    /** Gives focus back to the page on top; there while that page is at rest. */
    var restorePage: (() -> Boolean)? = null

    /**
     * Whether a page is on its way in or out. Until it is at rest no page can take focus, and the first thing that
     * could is the rail's Home, which would be no answer to opening a page.
     */
    val pageMoves: Boolean get() = pages > 0 && restorePage == null

    /** Whether what shows are pages that place focus themselves ([TvOwnPages]), and whether one of them has it now. */
    var ownPages by mutableStateOf(false)
    var inOwnPages = false

    /** Whether OK is down: a menu that a long press opens ([TvLayer]) waits until it is up again. */
    var okDown = false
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
fun Modifier.tvShowsOwnFocus(): Modifier = tvShowsOwnFocus { it.isFocused }

/** The same for a group whose items all show focus themselves. */
@Composable
private fun Modifier.tvShowsOwnFocusInside(): Modifier = tvShowsOwnFocus { it.hasFocus }

@Composable
private fun Modifier.tvShowsOwnFocus(isFocused: (FocusState) -> Boolean): Modifier {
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
    return onFocusChanged { focused = isFocused(it) }
}

/**
 * Pages under a [TvRemoteScope] that were made for a TV and need nothing from it but the remote's Back: Android TV's
 * (`ui/tv`), when they run elsewhere. For them the remote is as it is on Android TV: a key comes to what has focus
 * first and moves focus only if nothing took it, no ring is drawn, and focus goes where the pages put it. When
 * nothing has it, the next arrow key leads into them. The shared screens they show aren't in TV mode either.
 */
@OptIn(ExperimentalFoundationApi::class) // LocalBringIntoViewSpec
@Composable
fun TvOwnPages(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val host = checkNotNull(LocalTvFocusHost.current) { "TvOwnPages needs a TvRemoteScope" }
    DisposableEffect(host) {
        host.ownPages = true
        onDispose { host.ownPages = false }
    }
    Box(modifier.tvShowsOwnFocusInside().onFocusChanged { host.inOwnPages = it.hasFocus }) {
        CompositionLocalProvider(
            LocalTvMode provides false,
            LocalTvRemote provides null,
            LocalTvFocusHost provides null,
            LocalBringIntoViewSpec provides ComposesOwnScroll,
            content = content,
        )
    }
}

/** Compose's own scrolling to the focused item, which [TvSnapScrolling] turns off. */
internal object ComposesOwnScroll : BringIntoViewSpec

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
                // A page on its way in takes the focus itself once it is at rest.
                do {
                    withFrameNanos {}
                } while (focus.onRoot && host.pageMoves)
                if (focus.onRoot && !host.ownPages) host.passFocusOn(focusManager)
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
                if (event.type == KeyEventType.KeyDown) ring.wake(glide = true)
                host.takeKey(event, focusManager, focus.onRoot)
            }
            .onKeyEvent { event ->
                (if (host.inOwnPages) event.isDirection() else event.isHorizontal()) &&
                    focusManager.moveFocus(event.direction())
            },
    ) {
        CompositionLocalProvider(LocalTvFocusHost provides host) { content() }
        Box(Modifier.matchParentSize().graphicsLayer().drawBehind { ring.draw(this) })
    }
}

/** Gives focus from the whole screen to the page on top, or where that has nothing for it to the first item. */
private fun TvFocusHost.passFocusOn(focusManager: FocusManager) {
    if (restorePage?.invoke() != true) focusManager.moveFocus(FocusDirection.Enter)
}

/**
 * What the TV does with a key before anything under focus sees it; true when nothing else is to see it. A direction
 * that comes while the screens still place focus themselves moves nothing: from the whole screen, which has the focus
 * then ([onRoot]), each one would lead to the rail, and on a page that is being covered to an item nobody sees.
 */
private fun TvFocusHost.takeKey(event: KeyEvent, focusManager: FocusManager, onRoot: Boolean): Boolean {
    val down = event.type == KeyEventType.KeyDown
    if (event.isOk()) okDown = down
    if (inOwnPages) return false
    val taken = event.isVertical() && verticalFirst?.invoke(event) == true
    val placing = pageMoves || onRoot
    if (placing && !taken && event.isDirection()) {
        if (!pageMoves) passFocusOn(focusManager)
        return true
    }
    if (down) {
        keyPresses++
        goesUp = event.key == Key.DirectionUp
    }
    return taken || (event.isVertical() && moveFocus(focusManager, event.direction()))
}

/** Moves focus up or down. Up shows the page's top instead where nothing above takes focus. */
private fun TvFocusHost.moveFocus(focusManager: FocusManager, direction: FocusDirection): Boolean {
    if (focusManager.moveFocus(direction)) return true
    val showTop = showPageTop.takeIf { direction == FocusDirection.Up } ?: return false
    showTop()
    return true
}

@Stable
private class TvRootFocus {
    var within by mutableStateOf(true)
    var onRoot by mutableStateOf(false)
}

/** The keys a focused item takes for a press of the remote's OK. */
internal fun KeyEvent.isOk(): Boolean = key in OkKeys

private val OkKeys = setOf(Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar)

internal fun KeyEvent.isVertical(): Boolean =
    type == KeyEventType.KeyDown && (key == Key.DirectionUp || key == Key.DirectionDown)

internal fun KeyEvent.isHorizontal(): Boolean =
    type == KeyEventType.KeyDown && (key == Key.DirectionLeft || key == Key.DirectionRight)

internal fun KeyEvent.isDirection(): Boolean = isVertical() || isHorizontal()

internal fun KeyEvent.direction(): FocusDirection = when (key) {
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
        if (to !== ring) ring.release()
        ring = to
        if (isAttached) ring.watch(target)
    }

    override fun onAttach() = ring.watch(target)

    override fun onDetach() = ring.release()
}
