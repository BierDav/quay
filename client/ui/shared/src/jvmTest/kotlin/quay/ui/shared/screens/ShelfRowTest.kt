package quay.ui.shared.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTrackpadInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ShelfRowTest {
    @Test
    fun aFlungShelfComesToRestWithACardAtItsMargin() = runDesktopComposeUiTest(width = 600, height = 300) {
        val state = setShelf()

        onNodeWithTag("shelf").performTouchInput { swipeLeft(startX = 500f, endX = 330f, durationMillis = 80) }
        waitForIdle()

        assertTrue(state.firstVisibleItemIndex > 0, "the fling moved the shelf")
        assertEquals(0, state.firstVisibleItemScrollOffset, "a card rests right at the margin, not cut")
    }

    @Test
    fun aWheelSnapsBackToTheNearestCardAfterTheLastTick() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        mainClock.autoAdvance = false
        repeat(2) {
            wheel(1f)
            mainClock.advanceTimeBy(BETWEEN_TICKS_MS)
        }
        assertTrue(state.position() in 1 until HALF_STEP, "the wheel moved less than half a card")
        awaitWheelRelease(state)
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(0, state.position(), "the closest card was behind the wheel")
    }

    @Test
    fun aSmoothedWheelMovesFreelyUntilTheStreamEnds() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        mainClock.autoAdvance = false
        var previous = 0
        repeat(20) {
            wheel(0.2f)
            mainClock.advanceTimeBy(64L)
            val position = state.position()
            assertTrue(position > previous, "the shelf kept moving with the stream at step $it")
            previous = position
        }
        awaitWheelRelease(state)
        mainClock.advanceTimeBy(128L)
        assertEquals(previous, state.position(), "the last tick has been idle for less than 200 ms")
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(((previous + HALF_STEP) / STEP) * STEP, state.position(), "the nearest card lined up")
    }

    @Test
    fun aPanWaitsForRestingFingersAndThenForMomentum() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        mainClock.autoAdvance = false
        onNodeWithTag("shelf").performTrackpadInput {
            moveTo(center)
            panStart()
            repeat(4) { panMoveBy(Offset(20f, 0f)) }
        }
        mainClock.advanceTimeBy(64L)
        val held = state.position()
        assertTrue(held in (HALF_STEP + 1) until STEP, "the pan moved past the midpoint to $held")
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS * 3)
        assertEquals(held, state.position(), "resting fingers keep the shelf still")

        onNodeWithTag("shelf").performTrackpadInput { panEnd() }
        mainClock.advanceTimeBy(BETWEEN_TICKS_MS)
        repeat(3) {
            wheel(0.3f)
            mainClock.advanceTimeBy(BETWEEN_TICKS_MS)
        }
        assertTrue(state.position() in (held + 1) until STEP, "momentum moved the shelf freely")
        awaitWheelRelease(state)
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(STEP, state.position(), "the next card was closer")
    }

    @Test
    fun aPanWithoutMomentumSettlesAfterTheFingersLift() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        mainClock.autoAdvance = false
        onNodeWithTag("shelf").performTrackpadInput {
            moveTo(center)
            panStart()
            panMoveBy(Offset(90f, 0f))
            panEnd()
        }
        mainClock.advanceTimeBy(BETWEEN_TICKS_MS)
        assertEquals(90, state.position(), "lifting leaves time for momentum to arrive")
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(STEP, state.position(), "lifting alone lets the row settle")
    }

    @Test
    fun aFingerPressStopsTheWheelSnap() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        mainClock.autoAdvance = false
        wheel(2f)
        mainClock.advanceTimeBy(160L)
        awaitWheelRelease(state)
        val before = state.position()
        mainClock.advanceTimeBy(96L)
        val during = state.position()
        assertTrue(during in 1 until before, "the wheel snap was moving back")
        onNodeWithTag("shelf").performTouchInput { down(center) }
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(during, state.position(), "the shelf stayed under the finger")
        onNodeWithTag("shelf").performTouchInput { up() }
    }

    @Test
    fun anotherWheelTickInterruptsTheSnap() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        mainClock.autoAdvance = false
        wheel(2f)
        mainClock.advanceTimeBy(160L)
        awaitWheelRelease(state)
        val before = state.position()
        mainClock.advanceTimeBy(96L)
        val during = state.position()
        assertTrue(during in 1 until before, "the snap was moving back from $before through $during")

        wheel(0.3f)
        mainClock.advanceTimeBy(80L)
        val interrupted = state.position()
        assertTrue(interrupted > during, "the new tick moved the row forward")
        mainClock.advanceTimeBy(96L)
        assertEquals(interrupted, state.position(), "the old snap stopped")
        awaitWheelRelease(state)
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(0, state.firstVisibleItemScrollOffset, "the new tick settled too")
    }

    /** Compose's wheel receiver uses a timeout that can outlast the test clock's simulated frames. */
    private fun ComposeUiTest.awaitWheelRelease(state: LazyListState) {
        waitUntil(timeoutMillis = 2_000L) { !state.isScrollInProgress }
    }

    private fun ComposeUiTest.wheel(delta: Float) =
        onNodeWithTag("shelf").performMouseInput { scroll(delta, ScrollWheel.Horizontal) }

    /** The test shelf has 130 px cards separated by 12 px at the test's unit density. */
    private fun LazyListState.position() = firstVisibleItemIndex * STEP + firstVisibleItemScrollOffset

    private fun ComposeUiTest.setShelf(): LazyListState {
        val state = LazyListState()
        setContent {
            ShelfRow(
                contentPadding = PaddingValues(horizontal = 40.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.width(600.dp).testTag("shelf"),
                state = state,
            ) {
                items((0 until 40).toList()) { Box(Modifier.size(130.dp, 80.dp)) }
            }
        }
        return state
    }

    private companion object {
        const val STEP = 142
        const val HALF_STEP = STEP / 2
        const val BETWEEN_TICKS_MS = 112L
        const val WHEEL_SETTLE_MS = 1_000L
    }
}
