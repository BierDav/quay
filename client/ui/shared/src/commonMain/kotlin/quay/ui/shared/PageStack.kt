package quay.ui.shared

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FloatAnimationSpec
import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.NavigationEventHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TvPageFocus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** How dark a page gets while another one covers it; it lightens as the page over it moves away. */
private const val SCRIM_ALPHA = 0.32f

/** How far a covered page sits to the left, as a share of the width: about as far as on iOS. */
private const val PARALLAX = 0.3f

/**
 * Every page moves on this one spring, whether a click sends it or fingers let go of it, and it keeps the speed it
 * is given: a flick finishes sooner than a slow release, and a page sent the other way mid-flight turns around
 * where it is. Damped just under critical, it comes in fast and arrives at a walk instead of creeping the last
 * pixels, and what little it would overshoot (under 2 px on a wide window) is held at the page's place.
 */
private const val PAGE_DAMPING = 0.9f

/** How stiff the spring is: a page clicked in or away comes to rest in about 350-400 ms. */
private const val PAGE_STIFFNESS = 280f

/** How close (as a share of the width, a third of a pixel on a wide window) a page gets before it is at rest. */
private const val AT_REST = 0.0002f

/** At most how far ahead (a frame at 60 Hz) a page's spring starts, to make up for the frame it waits to start. */
private val MAX_LEAD = 16.milliseconds

/** A click reaches the stack a frame after it lands, so a page it moves starts that frame into its spring. */
private val ClickSpring = LeadingSpring(MAX_LEAD)

/** A release faster than this (widths a second) is taken as this fast, so a twitch at lift-off can't hurl a page. */
private const val MAX_RELEASE_SPEED = 6f

/** How long fingers have to stay still before a release carries no speed. */
private val STILL_AFTER = 80.milliseconds

/** The shadow a moving page casts on the one below, along its leading edge. */
private val SHADOW_WIDTH = 28.dp
private const val SHADOW_ALPHA = 0.5f

/** How near its place (as a share of the width) a page has to come before its shadow shows in full. */
private const val SHADOW_FADE = 0.15f

/** Whether the page showing this content is on top and at rest. */
@Suppress("CompositionLocalAllowlist") // Each page's screens can hold focus requests until it has arrived.
internal val LocalPageSettled = compositionLocalOf { true }

/**
 * Shows the top of [backStack], sliding pages in from the right over the one before, which shifts aside under a
 * scrim. Every page moves on its own spring, so a back swipe picks a page up wherever it is, even while it is
 * still sliding in, and lets it go with the fingers' speed. With [forward], a forward swipe brings the page that
 * was last gone back from in under the fingers, like Safari. [onSwipe] hears where a swipe has the pages, every
 * time the fingers move, and null once they let go. [timeSource] times the fingers, for tests.
 */
@Composable
internal fun PageStack(
    backStack: List<NavKey>,
    onBack: () -> Unit,
    entryDecorators: List<NavEntryDecorator<NavKey>>,
    entryProvider: (NavKey) -> NavEntry<NavKey>,
    modifier: Modifier = Modifier,
    forward: ForwardHistory? = null,
    onSwipe: ((PageSwipe?) -> Unit)? = null,
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    val scope = rememberCoroutineScope()
    val stack = remember(scope, timeSource) { PageStackState(scope, timeSource) }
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
    val latestBackStack by rememberUpdatedState(backStack)
    val latestOnSwipe by rememberUpdatedState(onSwipe)
    NavigationEventHandler(
        state = navigation,
        isBackEnabled = backStack.size > 1,
        onBackCancelled = stack::release,
        // The page carries on from the fingers at once; the pop that follows only takes it off the stack.
        onBackCompleted = {
            stack.completeBack()
            back()
        },
        isForwardEnabled = forward?.canGoForward == true,
        onForwardCancelled = stack::cancelForward,
        onForwardCompleted = { stack.completeForward { latestForward?.goForward() } },
    )
    LaunchedEffect(navigation, stack) {
        snapshotFlow { navigation.transitionState }.collect { state ->
            if (state !is NavigationEventTransitionState.InProgress) {
                latestOnSwipe?.invoke(null)
                return@collect
            }
            val progress = state.latestEvent.progress
            val here = latestBackStack.lastOrNull()
            val swipe = if (state.direction == NavigationEventTransitionState.TRANSITIONING_FORWARD) {
                val next = latestForward?.next
                stack.followForward(progress, next)
                PageSwipe(here, next, stack.forwardFraction)
            } else {
                stack.follow(progress)
                PageSwipe(here, latestBackStack.getOrNull(latestBackStack.lastIndex - 1), stack.backFraction)
            }
            latestOnSwipe?.invoke(swipe)
        }
    }

    val background = MaterialTheme.colorScheme.background
    val shown = stack.shown
    val tv = LocalTvMode.current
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
                        val focus = Modifier.onFocusChanged { holdsFocus = it.hasFocus }
                        if (tv) {
                            TvPageFocus(settled, holdsFocus, focus) { page.entry.Content() }
                        } else {
                            Box(focus) { page.entry.Content() }
                        }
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
        // Drawn left of the page, over the one below; a page at rest casts it off-screen, past the stack's edge.
        Box(
            Modifier.matchParentSize()
                .graphicsLayer {
                    alpha = shadowStrength(page)
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .drawWithCache {
                    val width = SHADOW_WIDTH.toPx()
                    val shadow = Brush.horizontalGradient(
                        0f to Color.Transparent,
                        0.5f to Color.Black.copy(alpha = SHADOW_ALPHA * 0.12f),
                        0.8f to Color.Black.copy(alpha = SHADOW_ALPHA * 0.45f),
                        1f to Color.Black.copy(alpha = SHADOW_ALPHA),
                        startX = -width,
                        endX = 0f,
                    )
                    onDrawBehind { drawRect(shadow, Offset(-width, 0f), Size(width, size.height)) }
                },
        )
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

/** How strong [page]'s shadow is: in full near its place, fading out as it reaches the right edge. */
private fun shadowStrength(page: Page): Float = ((1f - page.position) / SHADOW_FADE).coerceIn(0f, 1f)

/** How much of the page below [above] it covers, from 0 (gone) to 1 (fully over it). */
private fun coverage(above: Page?): Float = above?.let { 1f - it.position.coerceIn(0f, 1f) } ?: 0f

/** A swipe under way: it has taken the pages [fraction] of the way from [from], the page on top, to [to]. */
@Immutable
internal class PageSwipe(val from: NavKey?, val to: NavKey?, val fraction: Float)

/** One page: where it is, as a share of the width from its place (1 is gone off the right edge). */
@Stable
private class Page(val key: Any, entry: NavEntry<NavKey>, start: Float) {
    var entry by mutableStateOf(entry)
    val slide = Animatable(start)

    var arrived by mutableStateOf(false)

    /** Set while a back swipe holds the page, overriding [slide]. */
    var held by mutableStateOf<Float?>(null)

    /** The page sliding away after a finished back swipe, before the pop reaches the stack. */
    var away: Job? = null

    /** Where the page sits, or last sat, on the back stack: pages sliding out draw in this order. */
    var depth = 0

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
    private var pages by mutableStateOf(emptyList<Page>())
    private val leaving = mutableStateListOf<Page>()
    private var gestureStart = 0f
    private val velocity = ReleaseVelocity(timeSource)

    /** The page a forward swipe is bringing in, not yet on the back stack. */
    var peek by mutableStateOf<NavKey?>(null)
        private set
    private var forwardProgress: Float? = null
    private var forwardPage: Page? = null

    /** Where the forward swipe took the page up: off the right edge, or wherever a called-off swipe had left it. */
    private var forwardStart = 1f

    /** A called-off forward swipe sending its page back out, and the page; another swipe can catch it on the way. */
    private var forwardLeaving: Pair<Page, Job>? = null

    /** Takes in a new back stack and says how its top changed. */
    fun show(entries: List<NavEntry<NavKey>>): StackChange {
        val before = pages
        val move = StackMove.between(before.map { it.key }, entries.map { it.contentKey })
        val now = pagesFor(entries, incoming = entries.lastOrNull()?.takeIf { move == StackMove.Push })
        now.forEachIndexed { index, page -> page.depth = index }
        pages = now
        val oldTop = before.lastOrNull()
        val newTop = now.lastOrNull()
        if (oldTop == null || newTop == null || oldTop === newTop) return StackChange.None
        if (move == StackMove.Push && holdForForward(newTop)) return StackChange.None
        return when (move) {
            // A page on its way out that comes back (forward again) turns around where it is.
            StackMove.Push -> StackChange.Push(newTop).also { leaving.remove(newTop) }

            StackMove.Pop -> StackChange.Pop(oldTop).also { leave(oldTop) }

            // Anything else, like switching tabs, swaps the page at once.
            StackMove.Swap -> StackChange.Swap(newTop).also { leaving.remove(newTop) }
        }
    }

    /**
     * Sends [page] out under any page still sliding out from above it, so a quick second back doesn't draw the page
     * below over the one leaving ahead of it.
     */
    private fun leave(page: Page) {
        val above = leaving.indexOfFirst { it.depth > page.depth }
        if (above < 0) leaving += page else leaving.add(above, page)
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
            // Coming back while on its way out, a page turns around at the speed it had.
            is StackChange.Push -> scope.launch { change.page.slide.animateTo(0f, ClickSpring) }

            is StackChange.Pop -> scope.launch {
                val page = change.page
                val from = page.held
                val away = page.away
                when {
                    from != null -> letGo(page, from, target = 1f)
                    away?.isActive == true -> away.join()
                    else -> slideAway(page, page.slide.velocity, ClickSpring)
                }
                if (page.slide.value >= 1f) leaving.remove(page)
            }

            is StackChange.Swap -> scope.launch { change.page.slide.snapTo(0f) }

            StackChange.None -> Unit
        }
    }

    /**
     * Fingers let go of [page] at [from]: the spring takes it to [target] (its place at 0, or off the right edge at
     * 1) at the fingers' speed. Its first frame would show where they left it again, so it starts a step of the
     * fingers in, and the page carries on at the pace it was moving instead of pausing for a frame as they let go.
     */
    private suspend fun letGo(page: Page, from: Float, target: Float) {
        page.slide.snapTo(from)
        page.held = null
        val speed = velocity.value.coerceIn(-MAX_RELEASE_SPEED, MAX_RELEASE_SPEED)
        val spring = LeadingSpring(velocity.lastStep.coerceAtMost(MAX_LEAD))
        if (target >= 1f) slideAway(page, speed, spring) else page.slide.animateTo(0f, spring, speed)
    }

    /** Sends [page] off the right edge, done once it is out of sight rather than when the spring settles. */
    private suspend fun slideAway(page: Page, speed: Float, spring: AnimationSpec<Float>) = coroutineScope {
        launch gone@{
            page.slide.animateTo(1f, spring, initialVelocity = speed) {
                if (value >= 1f) this@gone.cancel()
            }
        }
    }

    /** The back swipe went through: the page goes on its way at once, without waiting a frame for the pop. */
    fun completeBack() {
        val top = pages.lastOrNull() ?: return
        val from = top.held ?: return
        top.away = scope.launch { letGo(top, from, target = 1f) }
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

    /** How far a back swipe has taken the top page off: 0 at its place, 1 gone. */
    val backFraction: Float get() = pages.lastOrNull()?.held ?: 0f

    /** How far a forward swipe has brought its page in: 0 not at all, 1 at its place. */
    val forwardFraction: Float get() = 1f - (forwardPage?.held ?: 1f)

    /** A forward swipe moved to [progress]: [next] comes in from the right under the fingers. */
    fun followForward(progress: Float, next: NavKey?) {
        if (peek == null) {
            if (next == null) return
            velocity.reset()
            forwardStart = 1f
            peek = next
        }
        if (forwardPage == null) catchLeaving()
        forwardProgress = progress
        forwardPage?.let {
            val position = forwardStart * (1f - progress.coerceIn(0f, 1f))
            velocity.add(position)
            it.held = position
        }
    }

    /** A forward swipe that starts while the last one's page still slides back out takes that page up where it is. */
    private fun catchLeaving() {
        val (page, job) = forwardLeaving ?: return
        forwardLeaving = null
        // Its slide, and letting go of the page once out of sight, stop here.
        job.cancel()
        velocity.reset()
        forwardStart = page.slide.value.coerceIn(0f, 1f)
        forwardPage = page
    }

    /** The forward swipe went through: the page joins the back stack through [go] and settles at its place. */
    fun completeForward(go: () -> Unit) {
        val page = forwardPage
        forwardPage = null
        forwardProgress = null
        peek = null
        go()
        val from = page?.held ?: return
        scope.launch { letGo(page, from, target = 0f) }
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
        val job = scope.launch {
            letGo(page, from, target = 1f)
            peek = null
            if (forwardLeaving?.first === page) forwardLeaving = null
        }
        forwardLeaving = page to job
    }

    /** The swipe was called off: the page slides home. */
    fun release() {
        val top = pages.lastOrNull() ?: return
        val from = top.held ?: return
        scope.launch { letGo(top, from, target = 0f) }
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

    /** How long the fingers took between their last two moves: about a frame, since they move the page once a frame. */
    var lastStep: Duration = Duration.ZERO
        private set

    fun reset() {
        last = null
        smoothed = 0f
        lastStep = Duration.ZERO
    }

    fun add(position: Float) {
        val now = time.markNow()
        val previous = last
        val seconds = (now - lastAt).inWholeNanoseconds / 1e9f
        if (previous != null && seconds > 0f) {
            val speed = (position - previous) / seconds
            // The first step counts in full, so a quick flick of a few frames isn't taken for a slower one.
            smoothed = if (lastStep == Duration.ZERO) speed else 0.6f * smoothed + 0.4f * speed
            lastStep = now - lastAt
        }
        last = position
        lastAt = now
    }
}

/** The page spring, already [lead] into its motion when it starts. */
private class LeadingSpring(lead: Duration) : FloatAnimationSpec {
    private val spring = FloatSpringSpec(PAGE_DAMPING, PAGE_STIFFNESS, AT_REST)
    private val lead = lead.inWholeNanoseconds

    override fun getValueFromNanos(
        playTimeNanos: Long,
        initialValue: Float,
        targetValue: Float,
        initialVelocity: Float,
    ) = spring.getValueFromNanos(playTimeNanos + lead, initialValue, targetValue, initialVelocity)

    override fun getVelocityFromNanos(
        playTimeNanos: Long,
        initialValue: Float,
        targetValue: Float,
        initialVelocity: Float,
    ) = spring.getVelocityFromNanos(playTimeNanos + lead, initialValue, targetValue, initialVelocity)

    override fun getDurationNanos(initialValue: Float, targetValue: Float, initialVelocity: Float) =
        (spring.getDurationNanos(initialValue, targetValue, initialVelocity) - lead).coerceAtLeast(0L)

    override fun getEndVelocity(initialValue: Float, targetValue: Float, initialVelocity: Float) =
        spring.getEndVelocity(initialValue, targetValue, initialVelocity)
}
