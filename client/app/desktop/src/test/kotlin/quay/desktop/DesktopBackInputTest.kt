package quay.desktop

import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopBackInputTest {
    @Test
    fun `mouse back pops once on release when there is a previous screen`() = runTest {
        val input = input()
        assertEquals(false, input.onBackButton(pressed = true))
        val back = RecordingBackHandler(input)

        assertTrue(input.onBackButton(pressed = true))
        assertEquals(0, back.completed)
        assertTrue(input.onBackButton(pressed = false))
        assertEquals(1, back.completed)
    }

    @Test
    fun `edge swipe follows the fingers one to one and goes back past the commit point`() = runTest {
        var captures = 0
        val input = input(onCapture = { captures++ })
        val back = RecordingBackHandler(input)

        assertEquals(0, input.onScroll(1, 120f, 15f, 2f))
        assertEquals(0, captures)
        assertEquals(1, input.onScroll(4, 120f, 25f, 0f))
        assertEquals(0.04f, back.progress.single())
        assertEquals(1, input.onScroll(4, 120f, 280f, 0f))
        assertEquals(0.32f, back.progress.last())
        assertEquals(1, input.onScroll(4, 120f, 10f, 0f))
        assertEquals(0, back.completed)
        // Letting go decides it at once; the page carries on from there.
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        assertEquals(1, back.completed)
        assertEquals(1, captures)
    }

    @Test
    fun `fingers that come down without scrolling hold the content until they leave`() = runTest {
        val calls = mutableListOf<String>()
        val input = input(onTouch = { calls += "touch" }, onLift = { calls += "lift" })

        assertEquals(0, input.onScroll(5, 0f, 0f, 0f))
        assertEquals(listOf("touch"), calls)
        assertEquals(0, input.onScroll(3, 0f, 0f, 0f))
        assertEquals(listOf("touch", "lift"), calls)

        // macOS ends a scroll once the fingers rest; they hold on until the trackpad no longer feels them.
        calls.clear()
        input.onFingers(2)
        input.onScroll(1, 500f, 0f, 0f)
        input.onScroll(2, 500f, 0f, 0f)
        assertEquals(listOf("touch"), calls)
        input.onFingers(0)
        assertEquals(listOf("touch", "lift"), calls)
    }

    @Test
    fun `vertical or nonedge scroll passes through and letting go short of the commit point cancels`() = runTest {
        val input = input()
        val back = RecordingBackHandler(input)

        assertEquals(0, input.onScroll(1, 175f, 120f, 0f))
        assertEquals(0, input.onScroll(1, 120f, 4f, 22f))
        assertEquals(0, input.onScroll(4, 120f, 120f, 0f))
        assertTrue(back.progress.isEmpty())

        assertEquals(1, input.onScroll(1, 120f, 150f, 0f))
        assertEquals(1, input.onScroll(4, 120f, 200f, 0f))
        // Back below the commit point before letting go.
        assertEquals(1, input.onScroll(4, 120f, -80f, 0f))
        input.onScroll(2, 120f, 0f, 0f)
        advanceTimeBy(1_000)
        assertEquals(1, back.cancelled)
        assertEquals(0, back.completed)
    }

    @Test
    fun `a quick flick goes back short of the commit point`() = runTest {
        val input = input()
        val back = RecordingBackHandler(input)

        assertEquals(1, input.onScroll(1, 120f, 30f, 0f))
        advanceTimeBy(16)
        assertEquals(1, input.onScroll(4, 120f, 40f, 0f))
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        advanceTimeBy(1_000)
        assertEquals(1, back.completed)
    }

    @Test
    fun `swipe waits for the fingers to lift when macOS ends the scroll while they rest`() = runTest {
        val input = input()
        val back = RecordingBackHandler(input)
        input.onFingers(2)

        assertEquals(1, input.onScroll(1, 120f, 350f, 0f))
        // The fingers rest: macOS ends the scroll gesture, but they are still down.
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        assertEquals(0, back.completed)
        assertEquals(0, back.cancelled)
        // They move on (back below the commit point) within the same touch, then lift.
        assertEquals(1, input.onScroll(1, 120f, -100f, 0f))
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        input.onFingers(0)
        advanceTimeBy(1_000)
        assertEquals(1, back.cancelled)
        assertEquals(0, back.completed)

        input.onFingers(2)
        assertEquals(1, input.onScroll(1, 120f, 350f, 0f))
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        assertEquals(0, back.completed)
        input.onFingers(0)
        advanceTimeBy(1_000)
        assertEquals(1, back.completed)
    }

    @Test
    fun `swipe away from the edge goes back once nothing scrolls back any more`() = runTest {
        val input = input()
        val back = RecordingBackHandler(input)

        assertEquals(0, input.onScroll(1, 400f, 0f, 0f))
        // Toward the left, a pull nothing scrolls stays a stretch.
        assertEquals(0, input.onScroll(4, 400f, -30f, 0f))
        assertFalse(input.pullBack())
        // A row under the fingers scrolls back to its start first.
        assertEquals(0, input.onScroll(4, 400f, 150f, 0f))
        assertTrue(back.progress.isEmpty())
        // Then scrolling finds nothing left to take the pull, and the swipe goes back from there.
        assertTrue(input.pullBack())
        assertEquals(1, input.onScroll(4, 400f, 350f, 0f))
        assertEquals(1, input.onScroll(2, 400f, 0f, 0f))
        advanceTimeBy(1_000)
        assertEquals(1, back.completed)
    }

    @Test
    fun `a pull to the left that nothing scrolls goes forward once let go far enough`() = runTest {
        val input = input(canGoForward = true)
        val handler = RecordingBackHandler(input)

        // Short of the commit point: it stays a stretch.
        assertEquals(0, input.onScroll(1, 400f, -30f, 0f))
        assertFalse(input.pullSideways())
        assertEquals(0, input.onScroll(4, 400f, -100f, 0f))
        // The next page follows the fingers in.
        assertEquals(0.1f, handler.forwardProgress.last())
        assertEquals(0, input.onScroll(2, 400f, 0f, 0f))
        assertEquals(1, handler.forwardCancelled)
        assertEquals(0, handler.forwardCompleted)

        // Far enough, and the stretch never turns into a back swipe.
        assertEquals(0, input.onScroll(1, 400f, -30f, 0f))
        assertFalse(input.pullSideways())
        assertEquals(0, input.onScroll(4, 400f, -350f, 0f))
        assertEquals(0, input.onScroll(2, 400f, 0f, 0f))
        assertEquals(1, handler.forwardCompleted)
    }

    private fun TestScope.input(
        canGoForward: Boolean = false,
        onTouch: () -> Unit = {},
        onLift: () -> Unit = {},
        onCapture: () -> Unit = {},
    ): DesktopBackInput = DesktopBackInput(
        edgeWidth = 128f,
        normalizeDistance = { it / 1_000f },
        onTouch = onTouch,
        onLift = onLift,
        onCapture = onCapture,
        clock = { 1_000_000_000L + testScheduler.currentTime * 1_000_000L },
        canGoForward = { canGoForward },
    )

    private class RecordingBackHandler(input: DesktopBackInput) :
        NavigationEventHandler<NavigationEventInfo>(
            NavigationEventInfo.None,
            isBackEnabled = true,
            isForwardEnabled = true,
        ) {
        init {
            NavigationEventDispatcher().apply {
                addInput(input)
                addHandler(this@RecordingBackHandler)
            }
        }
        val progress = mutableListOf<Float>()
        var completed = 0
        var cancelled = 0
        val forwardProgress = mutableListOf<Float>()
        var forwardCompleted = 0
        var forwardCancelled = 0

        override fun onForwardProgressed(event: NavigationEvent) {
            forwardProgress += event.progress
        }

        override fun onForwardCompleted() {
            forwardCompleted++
        }

        override fun onForwardCancelled() {
            forwardCancelled++
        }

        override fun onBackProgressed(event: NavigationEvent) {
            progress += event.progress
        }

        override fun onBackCompleted() {
            completed++
        }

        override fun onBackCancelled() {
            cancelled++
        }
    }
}
