package quay.ui.shared.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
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
    fun aWheelLeavesTheShelfWhereItScrolledIt() = runDesktopComposeUiTest(width = 600, height = 300) {
        val state = setShelf()

        // Less than a card's width (130dp and 12dp apart) on every desktop's wheel: a snap would move it to a card.
        onNodeWithTag("shelf").performMouseInput { scroll(3f, ScrollWheel.Horizontal) }
        // Past the wheel's own animation and the pause after which Compose ends its scroll with a fling.
        mainClock.advanceTimeBy(WHEEL_SETTLE_MS)
        waitForIdle()

        val offset = state.firstVisibleItemScrollOffset
        assertTrue(state.firstVisibleItemIndex > 0 || offset > 0, "the wheel moved the shelf")
        assertTrue(offset != 0, "the shelf rests where the wheel left it, not snapped to a card: $offset")

        // A finger's fling after it still snaps.
        onNodeWithTag("shelf").performTouchInput { swipeLeft(startX = 500f, endX = 330f, durationMillis = 80) }
        waitForIdle()
        assertEquals(0, state.firstVisibleItemScrollOffset, "a fling rests on a card again")
    }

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
        const val WHEEL_SETTLE_MS = 1_000L
    }
}
