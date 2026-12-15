package quay.desktop

import androidx.compose.runtime.MonotonicFrameClock
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `edge swipe follows half travel before clicking and committing`() = runTest {
        var captures = 0
        val input = input { captures++ }
        val back = RecordingBackHandler(input)

        assertEquals(0, input.onScroll(1, 120f, 15f, 2f))
        assertEquals(0, captures)
        assertTrue(input.onScroll(4, 120f, 25f, 0f) > 2)
        assertEquals(0.02f, back.progress.single())
        assertEquals(2, input.onScroll(4, 120f, 104f, 0f))
        assertEquals(1, input.onScroll(4, 120f, 10f, 0f))
        assertEquals(0, back.completed)
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        assertEquals(1, back.completed)
        assertEquals(1, captures)
    }

    @Test
    fun `vertical or nonedge scroll passes through and reversing past reattach cancels`() = runTest {
        val input = input()
        val back = RecordingBackHandler(input)

        assertEquals(0, input.onScroll(1, 175f, 120f, 0f))
        assertEquals(0, input.onScroll(1, 120f, 4f, 22f))
        assertEquals(0, input.onScroll(4, 120f, 120f, 0f))
        assertTrue(back.progress.isEmpty())

        assertEquals(2, input.onScroll(1, 120f, 150f, 0f))
        assertEquals(1, input.onScroll(4, 120f, -30f, 0f))
        assertEquals(2, input.onScroll(4, 120f, -8f, 0f))
        input.onScroll(2, 120f, 0f, 0f)
        advanceTimeBy(1_000)
        assertEquals(1, back.cancelled)
        assertEquals(0, back.completed)
    }

    @Test
    fun `swipe waits for the fingers to lift when macOS ends the scroll while they rest`() = runTest {
        val input = input()
        val back = RecordingBackHandler(input)
        input.onFingers(2)

        assertEquals(2, input.onScroll(1, 120f, 150f, 0f))
        // The fingers rest: macOS ends the scroll gesture, but they are still down.
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        assertEquals(0, back.completed)
        assertEquals(0, back.cancelled)
        // They move on (back past the reattach point) within the same touch, then lift.
        assertEquals(2, input.onScroll(1, 120f, -60f, 0f))
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        input.onFingers(0)
        advanceTimeBy(1_000)
        assertEquals(1, back.cancelled)
        assertEquals(0, back.completed)

        input.onFingers(2)
        assertEquals(2, input.onScroll(1, 120f, 150f, 0f))
        assertEquals(1, input.onScroll(2, 120f, 0f, 0f))
        assertEquals(0, back.completed)
        input.onFingers(0)
        assertEquals(1, back.completed)
    }

    private fun TestScope.input(onCapture: () -> Unit = {}): DesktopBackInput {
        val frames = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                delay(16L)
                return onFrame(testScheduler.currentTime * 1_000_000L)
            }
        }
        return DesktopBackInput(
            edgeWidth = 128f,
            normalizeDistance = { it / 1_000f },
            scope = backgroundScope + frames,
            onCapture = onCapture,
            clock = { 1_000_000_000L + testScheduler.currentTime * 1_000_000L },
        )
    }

    private class RecordingBackHandler(input: DesktopBackInput) :
        NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, isBackEnabled = true) {
        init {
            NavigationEventDispatcher().apply {
                addInput(input)
                addHandler(this@RecordingBackHandler)
            }
        }
        val progress = mutableListOf<Float>()
        var completed = 0
        var cancelled = 0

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
