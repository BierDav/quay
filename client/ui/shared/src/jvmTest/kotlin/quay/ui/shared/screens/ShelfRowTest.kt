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
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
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

        onNodeWithTag("shelf").performTouchInput { swipeLeft(startX = 500f, endX = 330f, durationMillis = 80) }
        waitForIdle()

        assertTrue(state.firstVisibleItemIndex > 0, "the fling moved the shelf")
        assertEquals(0, state.firstVisibleItemScrollOffset, "a card rests right at the margin, not cut")
    }
}
