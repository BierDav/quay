package quay.ui.shared

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.NavigationEventHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** How dark a page gets while another one covers it. */
private const val SCRIM_ALPHA = 0.32f

/** How far a covered page sits to the left, as a share of the width. */
private const val PARALLAX = 1f / 8f

/** How quickly a page that was let go mid-swipe slides home or away. */
private const val RELEASE_STIFFNESS = 500f

/** How long fingers have to stay still before a release carries no speed. */
private val STILL_AFTER = 80.milliseconds

/** Where a page leaving to the right is sent, so it doesn't linger at the edge at the end of its spring. */
private const val PAST_EDGE = 1.2f

/** Whether the page showing this content is on top and at rest. */
@Suppress("CompositionLocalAllowlist") // Each page's screens can hold focus requests until it has arrived.
internal val LocalPageSettled = compositionLocalOf { true }

/**
 * Shows the top of [backStack], sliding pages in from the right over the one before, which shifts aside under a
 * scrim. Every page moves on its own spring, so a back swipe picks a page up wherever it is, even while it is
 * still sliding in, and lets it go with the fingers' speed. With [forward], a forward swipe brings the page that
 * was last gone back from in under the fingers, like Safari. [timeSource] times the fingers, for tests.
 */
@Composable
internal fun PageStack(
    backStack: List<NavKey>,
    onBack: () -> Unit,
    entryDecorators: List<NavEntryDecorator<NavKey>>,
    entryProvider: (NavKey) -> NavEntry<NavKey>,
    modifier: Modifier = Modifier,
    forward: ForwardHistory? = null,
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    val scope = rememberCoroutineScope()
    val stack = remember(scope, timeSource) { PageStackState(scope, timeSource) }
    stack.slide = MaterialTheme.motionScheme.defaultSpatialSpec()
    // While a forward swipe brings the next page in, it shows on top before it joins the back stack.
    val shownKeys = stack.peek?.let { backStack + it } ?: backStack
    val entries = rememberDecoratedNavEntries(shownKeys, entryDecorators, entryProvider)
    val keys = entries.map { it.contentKey }
    val change = remember(keys) { stack.show(entries) }
    stack.refresh(entries)
    LaunchedEffect(change) { stack.animate(change) }

    val navigation = rememberNavigationEventState(NavigationEventInfo.None)
    val back by rememberUpdatedState(onBack)
    val latestForward by rememberUpdatedState(forward)
    NavigationEventHandler(
        state = navigation,
        isBackEnabled = backStack.size > 1,
        onBackCancelled = stack::release,
        // The page keeps where the swipe left it until the pop sends it on its way.
        onBackCompleted = { back() },
        isForwardEnabled = forward?.canGoForward == true,
        onForwardCancelled = stack::cancelForward,
        onForwardCompleted = { stack.completeForward { latestForward?.goForward() } },
    )
    LaunchedEffect(navigation, stack) {
        snapshotFlow { navigation.transitionState }.collect { state ->
            if (state !is NavigationEventTransitionState.InProgress) return@collect
            val progress = state.latestEvent.progress
            if (state.direction == NavigationEventTransitionState.TRANSITIONING_FORWARD) {
                stack.followForward(progress, latestForward?.next)
            } else {
                stack.follow(progress)
            }
        }
    }

    val background = MaterialTheme.colorScheme.background
    val shown = stack.shown
    Layout(
        modifier = modifier.fillMaxSize().clipToBounds(),
        content = {
            shown.forEachIndexed { index, page ->
                val above = shown.getOrNull(index + 1)
                key(page.key) {
                    // A page has arrived once it has been on screen for a frame, so focus requests find it placed.
                    LaunchedEffect(page) {
                        withFrameNanos {}
                        page.arrived = true
                    }
                    // Derived, so a page recomposes when it arrives or leaves, not on every frame it moves.
                    val settled by remember(page) { derivedStateOf { stack.settled(page) } }
                    // A covered page isn't placed, but a field in it could still hold focus and take keys typed
                    // on the page over it: let go of it once covered.
                    var holdsFocus by remember(page) { mutableStateOf(false) }
                    val focusManager = LocalFocusManager.current
                    LaunchedEffect(page) {
                        snapshotFlow { holdsFocus && stack.covered === page }.collect { stray ->
                            if (stray) focusManager.clearFocus(force = true)
                        }
                    }
                    PageFrame(page, above, background, settled) {
                        Box(Modifier.onFocusChanged { holdsFocus = it.hasFocus }) { page.entry.Content() }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            // A covered page stays composed and measured, ready for a back swipe, but isn't placed: it neither
            // draws nor takes input until the page over it moves.
            val covered = stack.covered
            placeables.forEachIndexed { index, placeable ->
                if (shown.getOrNull(index) !== covered) placeable.place(0, 0)
            }
        }
    }
}

@Composable
private fun PageFrame(page: Page, above: Page?, background: Color, settled: Boolean, content: @Composable () -> Unit) {
    // Moving a page or darkening it only moves and redraws layers: its content draws once, in a layer of its own.
    Box(
        Modifier.fillMaxSize()
            .graphicsLayer {
                // A page coming in stops at its place, so the page below never shows at its edge.
                translationX = (page.position.coerceAtLeast(0f) - coverage(above) * PARALLAX) * size.width
            }
            .background(background),
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer()) {
            CompositionLocalProvider(LocalPageSettled provides settled) { content() }
        }
        if (above != null) {
            Box(
                Modifier.matchParentSize().graphicsLayer().drawBehind {
                    val covered = coverage(above)
                    if (covered > 0f) drawRect(Color.Black, alpha = SCRIM_ALPHA * covered)
                },
            )
        }
    }
}

/** How much of the page below [above] it covers, from 0 (gone) to 1 (fully over it). */
private fun coverage(above: Page?): Float = above?.let { 1f - it.position.coerceIn(0f, 1f) } ?: 0f

/** One page: where it is, as a share of the width from its place (1 is gone off the right edge). */
@Stable
private class Page(val key: Any, entry: NavEntry<NavKey>, start: Float) {
    var entry by mutableStateOf(entry)
    val slide = Animatable(start)

    var arrived by mutableStateOf(false)

    /** Set while a back swipe holds the page, overriding [slide]. */
    var held by mutableStateOf<Float?>(null)

    val position: Float get() = held ?: slide.value
}

private enum class StackMove {
    Push,
    Pop,
    Swap,
    ;

    companion object {
        fun between(before: List<Any>, after: List<Any>): StackMove = when {
            before.isNotEmpty() && after.size > before.size && after.subList(0, before.size) == before -> Push
            after.isNotEmpty() && after.size < before.size && before.subList(0, after.size) == after -> Pop
            else -> Swap
        }
    }
}

private sealed interface StackChange {
    data object None : StackChange

    class Push(val page: Page) : StackChange

    class Pop(val page: Page) : StackChange

    class Swap(val page: Page) : StackChange
}

@Stable
private class PageStackState(private val scope: CoroutineScope, timeSource: TimeSource.WithComparableMarks) {
    var slide: FiniteAnimationSpec<Float> = spring()
    private var pages by mutableStateOf(emptyList<Page>())
    private val leaving = mutableStateListOf<Page>()
    private var gestureStart = 0f
    private val velocity = ReleaseVelocity(timeSource)

    /** The page a forward swipe is bringing in, not yet on the back stack. */
    var peek by mutableStateOf<NavKey?>(null)
        private set
    private var forwardProgress: Float? = null
    private var forwardPage: Page? = null

    /** Takes in a new back stack and says how its top changed. */
    fun show(entries: List<NavEntry<NavKey>>): StackChange {
        val before = pages
        val move = StackMove.between(before.map { it.key }, entries.map { it.contentKey })
        val now = pagesFor(entries, incoming = entries.lastOrNull()?.takeIf { move == StackMove.Push })
        pages = now
        val oldTop = before.lastOrNull()
        val newTop = now.lastOrNull()
        if (oldTop == null || newTop == null || oldTop === newTop) return StackChange.None
        if (move == StackMove.Push && holdForForward(newTop)) return StackChange.None
        return when (move) {
            // A page on its way out that comes back (forward again) turns around where it is.
            StackMove.Push -> StackChange.Push(newTop).also { leaving.remove(newTop) }

            StackMove.Pop -> StackChange.Pop(oldTop).also { leaving += oldTop }

            // Anything else, like switching tabs, swaps the page at once.
            StackMove.Swap -> StackChange.Swap(newTop).also { leaving.remove(newTop) }
        }
    }

    /** The pages for [entries], reusing those already shown; a new [incoming] page starts off the right edge. */
    private fun pagesFor(entries: List<NavEntry<NavKey>>, incoming: NavEntry<NavKey>?): List<Page> {
        val known = (pages + leaving).associateBy { it.key }
        return entries.map { entry ->
            known[entry.contentKey]?.also { it.entry = entry }
                ?: Page(entry.contentKey, entry, start = if (entry === incoming) 1f else 0f)
        }
    }

    /** Whether a forward swipe is bringing [page] in, in which case the swipe holds it. */
    private fun holdForForward(page: Page): Boolean {
        val progress = forwardProgress
        if (progress == null || forwardPage != null) return false
        forwardPage = page
        leaving.remove(page)
        page.held = 1f - progress
        return true
    }

    /** Keeps each page's entry current, so its content and decorations recompose with the latest. */
    fun refresh(entries: List<NavEntry<NavKey>>) {
        pages.zip(entries).forEach { (page, entry) -> if (page.entry !== entry) page.entry = entry }
    }

    fun animate(change: StackChange) {
        when (change) {
            is StackChange.Push -> scope.launch { change.page.slide.animateTo(0f, slide) }

            is StackChange.Pop -> scope.launch {
                val page = change.page
                val from = page.held
                if (from != null) page.slide.snapTo(from)
                page.held = null
                val speed = if (from != null) velocity.value else page.slide.velocity
                // Aimed past the edge so the page doesn't linger there at the end of the spring.
                val gone = launch gone@{
                    page.slide.animateTo(PAST_EDGE, spring(stiffness = RELEASE_STIFFNESS), initialVelocity = speed) {
                        if (value >= 1f) this@gone.cancel()
                    }
                }
                gone.join()
                if (page.slide.value >= 1f) leaving.remove(page)
            }

            is StackChange.Swap -> scope.launch { change.page.slide.snapTo(0f) }

            StackChange.None -> Unit
        }
    }

    /** A back swipe moved to [progress]: the top page follows, starting from wherever it was. */
    fun follow(progress: Float) {
        val top = pages.lastOrNull() ?: return
        if (top.held == null) {
            gestureStart = top.slide.value.coerceIn(0f, 1f)
            velocity.reset()
            scope.launch { top.slide.stop() }
        }
        val position = gestureStart + progress.coerceIn(0f, 1f) * (1f - gestureStart)
        velocity.add(position)
        top.held = position
    }

    /** A forward swipe moved to [progress]: [next] comes in from the right under the fingers. */
    fun followForward(progress: Float, next: NavKey?) {
        if (peek == null) {
            if (next == null) return
            velocity.reset()
            peek = next
        }
        forwardProgress = progress
        forwardPage?.let {
            val position = 1f - progress.coerceIn(0f, 1f)
            velocity.add(position)
            it.held = position
        }
    }

    /** The forward swipe went through: the page joins the back stack through [go] and settles at its place. */
    fun completeForward(go: () -> Unit) {
        val page = forwardPage
        forwardPage = null
        forwardProgress = null
        peek = null
        go()
        val from = page?.held ?: return
        scope.launch {
            page.slide.snapTo(from)
            page.held = null
            page.slide.animateTo(0f, spring(stiffness = RELEASE_STIFFNESS), initialVelocity = velocity.value)
        }
    }

    /** The forward swipe was called off: the page slides back out before it leaves the stack. */
    fun cancelForward() {
        val page = forwardPage
        forwardPage = null
        forwardProgress = null
        val from = page?.held
        if (from == null) {
            peek = null
            return
        }
        scope.launch {
            page.slide.snapTo(from)
            page.held = null
            val gone = launch gone@{
                page.slide.animateTo(
                    PAST_EDGE,
                    spring(stiffness = RELEASE_STIFFNESS),
                    initialVelocity = velocity.value,
                ) {
                    if (value >= 1f) this@gone.cancel()
                }
            }
            gone.join()
            peek = null
        }
    }

    /** The swipe was called off: the page slides home. */
    fun release() {
        val top = pages.lastOrNull() ?: return
        val from = top.held ?: return
        scope.launch {
            top.slide.snapTo(from)
            top.held = null
            top.slide.animateTo(0f, spring(stiffness = RELEASE_STIFFNESS), initialVelocity = velocity.value)
        }
    }

    /**
     * The pages to compose, bottom first: the one below the top, the top, and pages sliding out. Derived, so the
     * stack recomposes only when that set changes, not on every frame a page moves. The page below stays composed
     * while the top covers it, so a back swipe only has to place it instead of building it within one frame.
     */
    val shown: List<Page> by derivedStateOf {
        val top = pages.lastOrNull()
        val below = top?.let { pages.getOrNull(pages.lastIndex - 1) }
        listOfNotNull(below, top) + leaving.filter { it !== top && it !== below }
    }

    /**
     * The page below the top while the top rests over it, so nothing of it shows. Derived, so the stack places its
     * pages again only when the top starts or stops covering it, not on every frame the top moves.
     */
    val covered: Page? by derivedStateOf {
        val top = pages.lastOrNull()
        pages.getOrNull(pages.lastIndex - 1)?.takeIf {
            top != null && it !in leaving && top.held == null && top.position <= 0f
        }
    }

    fun settled(page: Page): Boolean =
        page.arrived && page === pages.lastOrNull() && page.held == null && !page.slide.isRunning && leaving.isEmpty()
}

/** The speed of a held page over the last moments of a swipe, in widths per second. */
private class ReleaseVelocity(private val time: TimeSource.WithComparableMarks) {
    private var last: Float? = null
    private var lastAt = time.markNow()
    private var smoothed = 0f

    /** Fingers that stopped before letting go carry no speed. */
    val value: Float get() = if (lastAt.elapsedNow() < STILL_AFTER) smoothed else 0f

    fun reset() {
        last = null
        smoothed = 0f
    }

    fun add(position: Float) {
        val now = time.markNow()
        val previous = last
        val seconds = (now - lastAt).inWholeNanoseconds / 1e9f
        if (previous != null && seconds > 0f) smoothed = 0.6f * smoothed + 0.4f * (position - previous) / seconds
        last = position
        lastAt = now
    }
}
