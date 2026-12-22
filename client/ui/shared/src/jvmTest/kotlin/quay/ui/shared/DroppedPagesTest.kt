package quay.ui.shared

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import quay.ui.shared.navigation.QuayRoute
import quay.ui.shared.restore.removeTitles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pages the app drops as it restores, because their titles are gone, are no pages to go forward to. */
@OptIn(ExperimentalTestApi::class)
class DroppedPagesTest {
    @Test
    fun aTitleDroppedAsTheAppRestoresCannotBeOpenedByGoingForward() = runDesktopComposeUiTest {
        val backStack = NavBackStack<NavKey>(QuayRoute.Home, QuayRoute.TitleDetail("gone"))
        val forward = ForwardHistory()
        setContent { TrackForwardHistory(backStack, forward) }
        waitForIdle()

        removeTitles(backStack, setOf("gone"), forward)
        waitForIdle()
        assertEquals(listOf<NavKey>(QuayRoute.Home), backStack.toList())
        assertFalse(forward.canGoForward, "a Mac forward swipe would open the deleted title again")

        // Going back by hand still can be undone.
        backStack.add(QuayRoute.TitleDetail("kept"))
        waitForIdle()
        backStack.removeAt(backStack.lastIndex)
        waitForIdle()
        assertTrue(forward.canGoForward)
    }
}
