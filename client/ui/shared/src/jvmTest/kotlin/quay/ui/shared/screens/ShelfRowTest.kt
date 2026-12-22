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
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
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
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ShelfRowTest {
    /** The speed the last fling did not use, sideways. */
    private var leftover = 0f
    private val afterFling = object : NestedScrollConnection {
        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            leftover = available.x
            return Velocity.Zero
        }
    }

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
    fun aPanWaitsForRestingFingersAndSettlesAsTheyLift() = runDesktopComposeUiTest(600, 300) {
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

        onNodeWithTag("shelf").performTrackpadInput {
            advanceEventTime(WHEEL_SETTLE_MS)
            panEnd()
        }
        mainClock.advanceTimeBy(BETWEEN_TICKS_MS)
        assertTrue(state.position() > held, "the shelf settles without waiting")
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(STEP, state.position(), "the closest card lined up")
    }

    @Test
    fun aPanFlingsOnAndComesToRestWithACardAtItsMargin() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf()
        flick(20f)
        val lifted = state.position()
        waitForIdle()
        assertTrue(state.position() > lifted + STEP, "the shelf ran on from $lifted to ${state.position()}")
        assertEquals(0, state.firstVisibleItemScrollOffset, "a card rests right at the margin, not cut")
    }

    @Test
    fun aFlingIntoEitherEndLeavesItsSpeedToTheOverscroll() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf(LazyListState(firstVisibleItemIndex = 34))
        flick(60f)
        waitForIdle()
        assertEquals(END, state.position(), "the shelf stays at its end, off the card grid")
        assertTrue(leftover < -1_000f, "the end cut the fling short at $leftover")

        runOnIdle { state.requestScrollToItem(2) }
        waitForIdle()
        flick(-60f)
        waitForIdle()
        assertEquals(0, state.position())
        assertTrue(leftover > 1_000f, "the start cut the fling short at $leftover")
    }

    @Test
    fun theVeryEndSuppressesTheSnap() = runDesktopComposeUiTest(600, 300) {
        val state = setShelf(LazyListState(firstVisibleItemIndex = 36))
        fun panAndRest(distance: Float) {
            onNodeWithTag("shelf").performTrackpadInput {
                moveTo(center)
                panStart()
                panMoveBy(Offset(distance, 0f))
                advanceEventTime(WHEEL_SETTLE_MS)
                panEnd()
            }
            waitForIdle()
        }
        panAndRest(90f)
        assertEquals(END, state.position(), "a pan that reached the end stays there")
        panAndRest(-20f)
        assertEquals(36 * STEP, state.position(), "short of the end, the shelf snaps again")
        wheel(10f)
        awaitWheelRelease(state)
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        assertEquals(END, state.position(), "so does a wheel")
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

    /** Pans [step] pixels a frame and lifts the fingers while they still move. */
    private fun ComposeUiTest.flick(step: Float) = onNodeWithTag("shelf").performTrackpadInput {
        moveTo(center)
        panStart()
        repeat(6) { panMoveBy(Offset(step, 0f)) }
        panEnd()
    }

    /** The test shelf has 130 px cards separated by 12 px at the test's unit density. */
    private fun LazyListState.position() = firstVisibleItemIndex * STEP + firstVisibleItemScrollOffset

    private fun ComposeUiTest.setShelf(state: LazyListState = LazyListState()): LazyListState {
        setContent {
            ShelfRow(
                contentPadding = PaddingValues(horizontal = 40.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.nestedScroll(afterFling).width(600.dp).testTag("shelf"),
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

        /** As far as the shelf scrolls, 36 px past its 37th card. */
        const val END = 36 * STEP + 36
        const val BETWEEN_TICKS_MS = 112L
        const val WHEEL_SETTLE_MS = 1_000L
    }
}
