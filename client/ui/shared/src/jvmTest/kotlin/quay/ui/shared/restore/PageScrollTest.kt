package quay.ui.shared.restore

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import quay.ui.shared.navigation.QuayRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PageScrollTest {
    private var items by mutableIntStateOf(0)
    private var state by mutableStateOf<LazyListState?>(null)

    /** Rows with stable keys, as Home's shelves have; null shows [items] rows keyed by index. */
    private var rows by mutableStateOf<List<String>?>(null)

    private fun memory(index: Int, offset: Int, key: String? = null) =
        PageMemory(SavedPage(QuayRoute.Home, index, offset, scrollKey = key))

    private fun ComposeUiTest.showList(memory: PageMemory) {
        setContent {
            CompositionLocalProvider(LocalPageMemory provides memory) {
                val keys = remember { PageItemKeys() }
                val list = rememberPageListState(keys)
                state = list
                LazyColumn(Modifier.fillMaxSize().testTag(LIST), state = list) {
                    pageItems(keys) {
                        val keyed = rows
                        if (keyed != null) {
                            items(keyed, key = { it }) { row -> Text(row, Modifier.height(50.dp)) }
                        } else {
                            items(items) { index -> Text("Item $index", Modifier.height(50.dp)) }
                        }
                    }
                }
            }
        }
    }

    private fun LazyListState.firstKey(): Any? =
        layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstVisibleItemIndex }?.key

    @Test
    fun aPageScrollsBackToWhereItWasOnceItsItemsLoad() = runDesktopComposeUiTest(300, 300) {
        val memory = memory(40, 20)
        showList(memory)
        waitForIdle()
        assertEquals(0, state?.firstVisibleItemIndex)

        // A feed loads in pages: the list follows it to its end until the place is there.
        items = 25
        waitForIdle()
        items = 60
        waitUntil(timeoutMillis = 5_000) { state?.firstVisibleItemIndex == 40 }
        assertEquals(20, state?.firstVisibleItemScrollOffset)
        assertNull(memory.pendingScroll)
    }

    @Test
    fun aPageRemembersWhereItsScrollSettles() = runDesktopComposeUiTest(300, 300) {
        val memory = PageMemory(null)
        items = 100
        showList(memory)
        waitForIdle()
        onNodeWithTag(LIST).performTouchInput { swipeUp() }
        waitForIdle()
        val index = state?.firstVisibleItemIndex ?: 0
        assertTrue(index > 0, "the swipe scrolled the list")
        assertEquals(index, memory.scrollIndex)
        assertEquals(state?.firstVisibleItemScrollOffset, memory.scrollOffset)
    }

    @Test
    fun theUserScrollingFirstWins() = runDesktopComposeUiTest(300, 300) {
        val memory = memory(80, 0)
        items = 30
        showList(memory)
        waitForIdle()
        // Still loading towards the saved place, the user takes over.
        onNodeWithTag(LIST).performTouchInput { swipeUp() }
        waitForIdle()
        assertNull(memory.pendingScroll)
        val shown = state?.firstVisibleItemIndex
        items = 100
        waitForIdle()
        assertEquals(shown, state?.firstVisibleItemIndex, "the list jumped to the saved place after the user scrolled")
    }

    @Test
    fun aPageScrollsBackToItsRowOnceItReplacesThePlaceholders() = runDesktopComposeUiTest(300, 300) {
        // Home last stood at its "drama" shelf, the 12th row.
        val memory = memory(12, 10, scrollKeyOf("drama"))
        // Placeholders fill the list first, as many as there will be rows: the index is there, the row isn't.
        rows = List(20) { "loading-$it" }
        showList(memory)
        waitForIdle()
        // The shelves arrive, with two more in front of the saved one than last time.
        rows = List(14) { "shelf-$it" } + "drama" + List(10) { "more-$it" }
        waitUntil(timeoutMillis = 5_000) { state?.firstKey() == "drama" }
        assertEquals(14, state?.firstVisibleItemIndex)
        assertEquals(10, state?.firstVisibleItemScrollOffset)
        assertNull(memory.pendingScroll)
    }

    @Test
    fun aPageFindsItsRowPushedPastTheScreenByNewShelves() = runDesktopComposeUiTest(300, 300) {
        // Home last stood at its "drama" shelf, the 12th row; the screen shows six.
        val memory = memory(12, 10, scrollKeyOf("drama"))
        rows = List(20) { "loading-$it" }
        showList(memory)
        waitForIdle()
        // Ten more shelves come in front of it than last time: off screen from the saved index, but loaded.
        rows = List(22) { "shelf-$it" } + "drama" + List(10) { "more-$it" }
        waitUntil(timeoutMillis = 5_000) { memory.pendingScroll == null }
        assertEquals("drama", state?.firstKey())
        assertEquals(22, state?.firstVisibleItemIndex)
        assertEquals(10, state?.firstVisibleItemScrollOffset)
    }

    @Test
    fun aPageFindsItsRowWhenItReplacesAnotherOffScreen() = runDesktopComposeUiTest(300, 300) {
        val memory = memory(12, 0, scrollKeyOf("drama"))
        rows = List(30) { "shelf-$it" }
        showList(memory)
        waitForIdle()
        // It waits at the saved index, which holds another row, for the list to change.
        assertEquals(12, state?.firstVisibleItemIndex)
        // The row turns up in place of one above the screen: neither the count nor the rows on screen change.
        rows = List(30) { if (it == 2) "drama" else "shelf-$it" }
        waitUntil(timeoutMillis = 5_000) { memory.pendingScroll == null }
        assertEquals("drama", state?.firstKey())
        assertEquals(2, state?.firstVisibleItemIndex)
    }

    @Test
    fun aRowThatIsGoneLeavesThePageAtItsIndex() = runDesktopComposeUiTest(300, 300) {
        val memory = memory(12, 0, scrollKeyOf("deleted"))
        rows = List(30) { "shelf-$it" }
        showList(memory)
        mainClock.advanceTimeBy(SCROLL_KEY_SETTLE_MS * 2)
        waitUntil(timeoutMillis = 5_000) { memory.pendingScroll == null }
        assertEquals(12, state?.firstVisibleItemIndex)
    }

    @Test
    fun aCardIsFoundInItsRow() {
        val rows = PageItemKeys()
        rows.keys = listOf("top", null, "library", "library-films").map(::scrollKeyOf)

        assertEquals(2, rows.rowOf("library:7"))
        assertEquals(3, rows.rowOf("library-films:7"))
        assertEquals(0, rows.rowOf("top"))
        assertNull(rows.rowOf("watchlist:7"))
    }

    @Test
    fun aPageRemembersTheKeyOfItsFirstRow() = runDesktopComposeUiTest(300, 300) {
        val memory = PageMemory(null)
        rows = List(40) { "shelf-$it" }
        showList(memory)
        waitForIdle()
        onNodeWithTag(LIST).performTouchInput { swipeUp() }
        waitForIdle()
        assertEquals(scrollKeyOf(state?.firstKey()), memory.scrollKey)
        assertTrue(memory.scrollIndex > 0)
    }

    private companion object {
        const val LIST = "list"
    }
}
