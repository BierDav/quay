package quay.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/**
 * How pages move over time: each transition is played frame by frame and every page's place recorded, as a share
 * of the width. The traces go to the test report, for plotting.
 */
@OptIn(ExperimentalTestApi::class)
class PageMotionTest {
    @Serializable
    private data class Screen(val name: String) : NavKey

    private class Fingers : NavigationEventInput() {
        fun start() = dispatchOnBackStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))

        fun move(progress: Float) =
            dispatchOnBackProgressed(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = progress))

        fun cancel() = dispatchOnBackCancelled()

        fun complete() = dispatchOnBackCompleted()

        fun startForward() = dispatchOnForwardStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_RIGHT))

        fun moveForward(progress: Float) =
            dispatchOnForwardProgressed(NavigationEvent(swipeEdge = NavigationEvent.EDGE_RIGHT, progress = progress))

        fun completeForward() = dispatchOnForwardCompleted()
    }

    /** One frame: when (ms after the gesture or click let go), and where each page and the title's hero were. */
    private data class Sample(val ms: Long, val title: Float?, val home: Float?, val heroInPage: Float?)

    private val backStack = NavBackStack<NavKey>(Screen("home"))
    private val forward = ForwardHistory()
    private val fingers = Fingers()
    private val time = TestTimeSource()

    private fun ComposeUiTest.showStack() {
        setContent {
            val owner = rememberNavigationEventDispatcherOwner(parent = null)
            DisposableEffect(owner) {
                owner.navigationEventDispatcher.addInput(fingers)
                onDispose { owner.navigationEventDispatcher.removeInput(fingers) }
            }
            TrackForwardHistory(backStack, forward)
            CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
                MaterialTheme {
                    Box(Modifier.size(WIDTH.dp)) {
                        PageStack(
                            backStack = backStack,
                            onBack = { backStack.removeAt(backStack.lastIndex) },
                            forward = forward,
                            entryDecorators = emptyList(),
                            entryProvider = { key ->
                                NavEntry(key) {
                                    val name = (key as Screen).name
                                    Box(Modifier.fillMaxSize().testTag(name)) {
                                        // Like the title's backdrop, pinned to the page's right edge.
                                        Box(Modifier.align(Alignment.TopEnd).size(240.dp, 135.dp).testTag("$name-hero"))
                                    }
                                }
                            },
                            timeSource = time,
                        )
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.place(tag: String): Float? =
        runCatching { onNodeWithTag(tag).getUnclippedBoundsInRoot().left.value / WIDTH }.getOrNull()
            ?.takeIf { onNodeWithTag(tag).fetchSemanticsNode().layoutInfo.isPlaced }

    private fun ComposeUiTest.frame() {
        time += FRAME_MS.milliseconds
        mainClock.advanceTimeBy(FRAME_MS)
    }

    private fun ComposeUiTest.sample(ms: Long): Sample {
        val title = place("title")
        val hero = place("title-hero")
        return Sample(ms, title, place("home"), if (title != null && hero != null) hero - title else null)
    }

    /** Plays [frames] frames, recording each. */
    private fun ComposeUiTest.record(name: String, frames: Int = 50): List<Sample> {
        // As on a real device, what the fingers or a click started gets going before the next frame.
        waitForIdle()
        val samples = (0..frames).map { index ->
            if (index > 0) frame()
            sample(index * FRAME_MS)
        }
        // Kept in the test report, for plotting.
        samples.forEach { println("TRACE,$name,${it.ms},${it.title ?: ""},${it.home ?: ""}") }
        return samples
    }

    /** Moves the fingers at [speed] widths a second until [until], then lets go. */
    private fun ComposeUiTest.swipeBack(speed: Float, until: Float) {
        fingers.start()
        var progress = 0f
        while (progress < until) {
            progress = (progress + speed * FRAME_MS / 1000f).coerceAtMost(until)
            fingers.move(progress)
            frame()
        }
    }

    private fun ComposeUiTest.openTitle() {
        backStack.add(Screen("title"))
        repeat(60) { frame() }
    }

    private fun ComposeUiTest.start() {
        showStack()
        mainClock.autoAdvance = false
        repeat(5) { frame() }
    }

    @Test
    fun clickingIntoAPageSettlesWithinAFewHundredMilliseconds() = runDesktopComposeUiTest {
        start()
        backStack.add(Screen("title"))
        val samples = record("push")
        assertSettles(samples, at = 0f, within = 520)
        assertEveryFrameTowards(samples, target = 0f)
    }

    @Test
    fun clickingBackSettlesWithinAFewHundredMilliseconds() = runDesktopComposeUiTest {
        start()
        openTitle()
        backStack.removeAt(backStack.lastIndex)
        val samples = record("back")
        assertTrue(samples.last().title == null, "the page is gone")
        val gone = samples.first { it.title == null }.ms
        assertTrue(gone in 280..520, "a page clicked away leaves in ${gone}ms")
        assertEveryFrameTowards(samples, target = 1f)
        assertRevealedPageComesToRest(samples)
    }

    @Test
    fun aFlickFinishesSoonerThanASlowRelease() = runDesktopComposeUiTest {
        start()
        openTitle()
        swipeBack(speed = 0.5f, until = 0.45f)
        fingers.complete()
        val slow = record("slow")
        repeat(30) { frame() }

        backStack.add(Screen("title"))
        repeat(60) { frame() }
        swipeBack(speed = 3.5f, until = 0.25f)
        fingers.complete()
        val fast = record("fast")

        // Flicked from further back, the page is still nearly out of sight no later.
        assertTrue((slow.take(2) + fast.take(2)).all { it.title != null }, "both pages start in sight")
        val slowOut = slow.first { it.title == null || it.title >= 0.9f }.ms
        val fastOut = fast.first { it.title == null || it.title >= 0.9f }.ms
        assertTrue(fastOut <= slowOut, "a flick from further back is out of sight no later: $fastOut vs $slowOut ms")
        assertRevealedPageComesToRest(slow)
        assertRevealedPageComesToRest(fast)
    }

    @Test
    fun aFasterReleaseCarriesThePageFurtherOnItsFirstFrame() = runDesktopComposeUiTest {
        start()
        openTitle()
        // Let go at the same place, with the fingers moving once a frame, slowly and then quickly: the spring pulls
        // both the same way, so only the fingers' speed can tell the first frames apart.
        swipeBack(speed = 0.6f, until = 0.3f)
        fingers.complete()
        val slow = record("same-place-slow", frames = 2)
        repeat(30) { frame() }
        backStack.add(Screen("title"))
        repeat(60) { frame() }
        swipeBack(speed = 3f, until = 0.3f)
        fingers.complete()
        val fast = record("same-place-fast", frames = 2)

        val slowStep = firstStep(slow, from = 0.3f)
        val fastStep = firstStep(fast, from = 0.3f)
        // By a good part of what the extra 2.4 widths a second cover in a frame (0.038), less what damping takes.
        assertTrue(fastStep - slowStep > 0.01f, "a faster release moves further at once: $fastStep vs $slowStep")
    }

    /** How far the page moved on the first frame after letting go at [from]; it has to be in sight on both. */
    private fun firstStep(samples: List<Sample>, from: Float): Float {
        val start = assertNotNull(samples[0].title, "the page is in sight when let go")
        val next = assertNotNull(samples[1].title, "the page is in sight a frame later")
        assertEquals(from, start, 1e-4f)
        return next - start
    }

    @Test
    fun aCalledOffSwipeSettlesHome() = runDesktopComposeUiTest {
        start()
        openTitle()
        swipeBack(speed = 0.8f, until = 0.25f)
        // Fingers that rest before letting go carry no speed.
        repeat(8) { frame() }
        fingers.cancel()
        val samples = record("cancel")
        assertSettles(samples, at = 0f, within = 520)
        assertEveryFrameTowards(samples, target = 0f)
    }

    @Test
    fun aForwardSwipeSettlesIn() = runDesktopComposeUiTest {
        start()
        openTitle()
        fingers.start()
        fingers.complete()
        repeat(40) { frame() }
        fingers.startForward()
        var progress = 0f
        while (progress < 0.45f) {
            progress = (progress + 1.2f * FRAME_MS / 1000f).coerceAtMost(0.45f)
            fingers.moveForward(progress)
            frame()
        }
        fingers.completeForward()
        val samples = record("forward")
        assertSettles(samples, at = 0f, within = 520)
        assertEveryFrameTowards(samples, target = 0f)
    }

    @Test
    fun theHeroNeverMovesAgainstItsPage() = runDesktopComposeUiTest {
        start()
        backStack.add(Screen("title"))
        val push = record("hero-push")
        swipeBack(speed = 0.6f, until = 0.2f)
        fingers.cancel()
        val cancel = record("hero-cancel")
        swipeBack(speed = 3f, until = 0.3f)
        fingers.complete()
        val back = record("hero-back")
        val offsets = (push + cancel + back).mapNotNull { it.heroInPage }
        assertTrue(offsets.isNotEmpty())
        // The hero sits at the page's right edge on every frame, wherever the page is: only the page moves.
        offsets.forEach { assertEquals(offsets.first(), it, 0.5f / WIDTH) }
        // And the page itself never passes its place, so the hero never leaves the window's right edge.
        (push + cancel).forEach { sample ->
            sample.title?.let { assertTrue(it >= 0f, "the page passed its place: $it") }
        }
    }

    /** Within [within] ms the page reaches [at] and stays, and its last step there is too small to see. */
    private fun assertSettles(samples: List<Sample>, at: Float, within: Long) {
        val rest = samples.indexOfFirst { s ->
            samples.drop(samples.indexOf(s)).all { abs((it.title ?: 1f) - at) < 1e-4f }
        }
        assertTrue(rest >= 0, "the page never comes to rest: ${samples.map { it.title }}")
        assertTrue(samples[rest].ms <= within, "the page takes ${samples[rest].ms}ms to come to rest")
        if (rest > 0) {
            val lastStep = abs((samples[rest - 1].title ?: 1f) - at)
            assertTrue(lastStep < MAX_LAST_STEP, "the page jumps the last ${lastStep * WIDTH}dp into place")
        }
    }

    /** The page heads for [target] on every frame: no stall on the way, no turning back. */
    private fun assertEveryFrameTowards(samples: List<Sample>, target: Float) {
        // At 1 the page is wholly out of the window, so any further out looks the same: a spring that runs past it
        // there turns back nowhere anyone sees.
        val places = samples.mapNotNull { it.title?.coerceAtMost(1f) }
        places.zipWithNext().forEach { (a, b) ->
            assertTrue(abs(b - target) <= abs(a - target) + 1e-6f, "the page turned back from $a to $b")
        }
    }

    /** The page below comes to rest at its place without a jump on the last frame. */
    private fun assertRevealedPageComesToRest(samples: List<Sample>) {
        val homes = samples.mapNotNull { it.home }
        assertEquals(0f, homes.last(), 1e-4f)
        val steps = homes.zipWithNext { a, b -> b - a }
        val lastMoving = steps.indexOfLast { abs(it) > 1e-5f }
        if (lastMoving >= 0) {
            assertTrue(abs(steps[lastMoving]) < MAX_LAST_STEP, "the page below stops dead: ${steps.takeLast(8)}")
        }
    }

    private companion object {
        const val WIDTH = 1000
        const val FRAME_MS = 16L

        /** About two pixels on a 1,440-pixel-wide window: a page landing at a walk, not one snapping into place. */
        const val MAX_LAST_STEP = 0.0015f
    }
}
