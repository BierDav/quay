package quay.ui.shared.tv

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusEnterExitScope
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.launch
import quay.ui.shared.LocalPageSettled

/**
 * How many frames (three seconds at 60 Hz) a new page keeps trying to take focus while its content loads, unless
 * the remote moves focus first.
 */
private const val ARRIVAL_FRAMES = 180

/** The item a page on a TV focuses when it first arrives, once a screen has marked one with [tvInitialFocus]. */
internal class TvInitialFocus {
    val requester = FocusRequester()
    var marked = 0

    /** Gives the marked item focus; false while there is none. */
    fun enter(): Boolean = marked > 0 && requester.enter()
}

@Suppress("CompositionLocalAllowlist") // Each page's screen marks its main action for the page around it.
internal val LocalTvInitialFocus = staticCompositionLocalOf<TvInitialFocus?> { null }

/**
 * Marks the item a TV remote lands on when its page opens, such as a title's watch button, while [enabled]; nothing
 * off a TV.
 */
@Composable
internal fun Modifier.tvInitialFocus(enabled: Boolean = true): Modifier {
    val initial = LocalTvInitialFocus.current?.takeIf { enabled } ?: return this
    DisposableEffect(initial) {
        initial.marked++
        onDispose { initial.marked-- }
    }
    return focusRequester(initial.requester)
}

/** What one page knows about its focus. */
@Stable
internal class TvFocusMemory {
    /** Which registered item last had focus; see [tvRememberFocus]. */
    var last by mutableStateOf<FocusRequester?>(null)

    /** Whether something on the page has focus. While nothing has, focus is to come back to [last]. */
    var holdsFocus by mutableStateOf(false)
}

/** The focus memory of the page around the content, on a TV; null everywhere else. */
@Suppress("CompositionLocalAllowlist") // Items deep in a page's rows report focus to the page around them.
internal val LocalTvFocusMemory = staticCompositionLocalOf<TvFocusMemory?> { null }

/**
 * Lets the page around this item give it focus again when the page comes back to the top on a TV, like Android
 * TV's restorable focus. Goes before the item's clickable; nothing outside TV mode.
 */
@Composable
internal fun Modifier.tvRememberFocus(): Modifier {
    val memory = LocalTvFocusMemory.current ?: return this
    val requester = remember { FocusRequester() }
    DisposableEffect(memory, requester) {
        onDispose { if (memory.last === requester) memory.last = null }
    }
    return focusRequester(requester).onFocusChanged { if (it.isFocused) memory.last = requester }
}

/**
 * A text field that can be all there is on its page: on a TV, Down leads from it to the rail when nothing is below it,
 * since Left and Right only move the field's cursor. A field among other items goes without: the remote gets to the
 * rail from those, and Down from the page's last field leads nowhere, as from any last item. Nothing outside TV mode.
 */
@Composable
internal fun Modifier.tvTextField(): Modifier {
    val host = LocalTvFocusHost.current ?: return this
    // The focus root has tried Down before the field gets it.
    return onPreviewKeyEvent { event ->
        event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown && host.rail.enter()
    }
}

/** The rail beside the pages, as the TV's focus root and the pages know it. */
@Stable
internal class TvRail {
    /** The destination that is open, where the remote enters the rail. */
    val open = FocusRequester()

    /** Whether one of the rail's items has focus. */
    var hasFocus by mutableStateOf(false)

    /** Gives focus to the open destination; false while there is no rail. */
    fun enter(): Boolean = open.enter()
}

/**
 * The rail beside the pages on a TV: the remote enters it on the destination that is open ([tvRailItem]), as on Android
 * TV, not on whichever is nearest, and the key towards the pages (Right, or Left right to left) gives focus back to the
 * page on top. Pages draw under the rail to the window's edge, so Compose finds nothing beside it to move focus to.
 * Nothing off a TV.
 */
@Composable
internal fun Modifier.tvRailFocus(): Modifier {
    val host = LocalTvFocusHost.current ?: return this
    val towardsPage = if (LocalLayoutDirection.current == LayoutDirection.Ltr) Key.DirectionRight else Key.DirectionLeft
    return onKeyEvent { event ->
        event.type == KeyEventType.KeyDown && event.key == towardsPage && host.restorePage?.invoke() == true
    }
        .onFocusChanged { host.rail.hasFocus = it.hasFocus }
        .focusProperties { onEnter = { host.rail.enter() } }
        .focusGroup()
}

/** One of the rail's destinations, which may be the [open] one. Nothing off a TV. */
@Composable
internal fun Modifier.tvRailItem(open: Boolean): Modifier {
    val rail = LocalTvFocusHost.current?.rail?.takeIf { open } ?: return this
    return focusRequester(rail.open)
}

/**
 * Items side by side on a page: on a TV, the key towards the rail leads there from the first of them, and the other one
 * stays on the last. Without this both go on to whatever is nearest in another row. Nothing off a TV.
 */
@Composable
internal fun Modifier.tvRow(): Modifier {
    val host = LocalTvFocusHost.current ?: return this
    val towardsRail =
        if (LocalLayoutDirection.current == LayoutDirection.Ltr) FocusDirection.Left else FocusDirection.Right
    return focusProperties {
        onExit = {
            val sideways = requestedFocusDirection == FocusDirection.Left ||
                requestedFocusDirection == FocusDirection.Right
            val toRail = requestedFocusDirection == towardsRail && host.rail.enter()
            if (sideways && !toRail) cancelFocusChange()
        }
    }.focusGroup()
}

/**
 * Back on a TV further down a page: shows the page's top and gives focus to the item it opened on, as on Android TV.
 * Goes before the page's content, whose own handlers (an open menu's, say) come first then. Nothing off a TV.
 */
@Composable
internal fun TvBackToTop(state: LazyListState) {
    val host = LocalTvFocusHost.current ?: return
    val memory = LocalTvFocusMemory.current
    val scope = rememberCoroutineScope()
    val scrolled by remember(state) {
        derivedStateOf { state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0 }
    }
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = scrolled && LocalPageSettled.current) {
        scope.launch {
            state.scrollToItem(0)
            // Laid out first, so the top's items can take focus.
            withFrameNanos {}
            memory?.last = null
            host.restorePage?.invoke()
        }
    }
}

/**
 * One page of the page stack on a TV. When it arrives on top it takes focus: the item its screen marked with
 * [tvInitialFocus], or else its first item, trying again while its content loads until the remote moves focus.
 * When it comes back to the top (the page above it closed) it gives focus back to the item that last had it, the
 * card that opened the page above say, if that item remembers focus ([tvRememberFocus]). Up and Down stay in the page:
 * past its last item they would lead to the rail, which is no way to go on. [settled] says whether the page is on top
 * and at rest, [holdsFocus] whether something in it has focus.
 */
@Composable
internal fun TvPageFocus(
    settled: Boolean,
    holdsFocus: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val group = remember { FocusRequester() }
    val initial = remember { TvInitialFocus() }
    val memory = remember { TvFocusMemory() }
    val host = LocalTvFocusHost.current
    var arrivedBefore by remember { mutableStateOf(false) }
    val holds by rememberUpdatedState(holdsFocus)
    val restore: () -> Boolean = remember(host) {
        {
            // The page places the focus now, not the remote.
            host?.goesUp = false
            memory.last?.enter() == true || initial.enter() || group.enter()
        }
    }
    LaunchedEffect(settled) {
        when {
            !settled -> Unit

            arrivedBefore -> if (!holds) {
                withFrameNanos {}
                restore()
            }

            else -> {
                arrivedBefore = true
                arrive(initial, group, host) { holds }
            }
        }
    }
    DisposableEffect(host) {
        host?.let { it.pages++ }
        onDispose { host?.let { it.pages-- } }
    }
    // While on top, this page is where focus goes back to when it falls out of the app.
    DisposableEffect(host, settled) {
        if (settled) host?.restorePage = restore
        onDispose { if (host?.restorePage === restore) host.restorePage = null }
    }
    CompositionLocalProvider(LocalTvInitialFocus provides initial, LocalTvFocusMemory provides memory) {
        val exit: FocusEnterExitScope.() -> Unit = remember {
            {
                val vertical = requestedFocusDirection == FocusDirection.Up ||
                    requestedFocusDirection == FocusDirection.Down
                if (vertical) cancelFocusChange()
            }
        }
        Box(
            modifier.focusRequester(group).onFocusChanged { memory.holdsFocus = it.hasFocus }
                .focusProperties { onExit = exit }.focusGroup(),
        ) { content() }
    }
}

/**
 * A page's first arrival: focus goes to its marked item once that is there, and until then to its first item, so
 * the remote works at once. A page still loading may have nothing to focus yet; it keeps trying until it has, or
 * until the remote has moved focus somewhere ([TvFocusHost.keyPresses]).
 */
private suspend fun arrive(initial: TvInitialFocus, group: FocusRequester, host: TvFocusHost?, holds: () -> Boolean) {
    val pressed = host?.keyPresses ?: 0
    repeat(ARRIVAL_FRAMES) {
        withFrameNanos {}
        if ((host?.keyPresses ?: 0) != pressed) return
        if (initial.enter()) return
        if (!holds()) group.enter()
    }
}

private fun FocusRequester.enter(): Boolean = runCatching { requestFocus(FocusDirection.Enter) }.getOrDefault(false)
