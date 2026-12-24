package quay.ui.shared.tv

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TvSnapScrollTest {
    @Test
    fun `on a TV a list shows the item the remote focuses in the very next frames, without a glide`() =
        runDesktopComposeUiTest(480, 270) {
            setContent {
                TvRemoteScope(TvRemote(), onExit = {}) {
                    val state = rememberLazyListState()
                    LazyColumn(
                        Modifier.fillMaxSize().testTag(LIST).tvSnapScroll(state, Orientation.Vertical),
                        state = state,
                    ) {
                        items(30) { index ->
                            Button(onClick = {}, modifier = Modifier.height(80.dp)) { Text("Item $index") }
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Item 0" }
            mainClock.autoAdvance = false
            repeat(6) { index ->
                onRoot().performKeyInput { pressKey(Key.DirectionDown) }
                // A spring would still be on its way after two frames; a snap is there.
                repeat(2) { mainClock.advanceTimeByFrame() }
                assertEquals("Item ${index + 1}", focusedLabel())
                assertTrue(focusedShowsWhole(), "item ${index + 1} shows whole")
            }
        }

    @Test
    fun `up leads to the top of the page where its first items show there too`() = runDesktopComposeUiTest(480, 270) {
        setContent {
            TvRemoteScope(TvRemote(), onExit = {}) {
                val state = rememberLazyListState()
                LazyColumn(
                    Modifier.fillMaxSize().testTag(LIST).tvSnapScroll(state, Orientation.Vertical),
                    state = state,
                ) {
                    item {
                        Column(Modifier.testTag(TOP).tvPageTop()) {
                            Spacer(Modifier.height(100.dp))
                            Button(onClick = {}, modifier = Modifier.height(40.dp)) { Text("In sight") }
                            Spacer(Modifier.height(150.dp))
                            Button(onClick = {}, modifier = Modifier.height(40.dp)) { Text("Below") }
                        }
                    }
                    items(5) { index ->
                        Button(onClick = {}, modifier = Modifier.height(80.dp)) { Text("Item $index") }
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "In sight" }
        repeat(5) { onRoot().performKeyInput { pressKey(Key.DirectionDown) } }
        assertEquals("Item 3", focusedLabel())
        repeat(4) { onRoot().performKeyInput { pressKey(Key.DirectionUp) } }
        assertEquals("Below", focusedLabel())
        val below = onAllNodes(isFocused()).fetchSemanticsNodes().single().boundsInRoot
        assertEquals(TvFocusRoom.value, below.top, "too far down to show from the top: only as far as shows it")
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        assertEquals("In sight", focusedLabel())
        assertEquals(0f, onNodeWithTag(TOP).fetchSemanticsNode().positionInRoot.y, "the page's top")
    }

    @Test
    fun `up keeps an item in sight that doesn't show from the top of the page`() = runDesktopComposeUiTest(480, 270) {
        setContent {
            TvRemoteScope(TvRemote(), onExit = {}) {
                val state = rememberLazyListState()
                LazyColumn(
                    Modifier.fillMaxSize().testTag(LIST).tvSnapScroll(state, Orientation.Vertical),
                    state = state,
                ) {
                    item {
                        Column(Modifier.testTag(TOP).tvPageTop()) {
                            Spacer(Modifier.height(300.dp))
                            Button(onClick = {}, modifier = Modifier.height(40.dp)) { Text("Below") }
                        }
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Below" }
        waitForIdle()
        onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        assertEquals("Below", focusedLabel())
        assertTrue(focusedShowsWhole(), "it is in sight")
        assertTrue(onNodeWithTag(TOP).fetchSemanticsNode().positionInRoot.y < 0f)
    }

    @Test
    fun `nothing marks a page's top off a TV`() = runDesktopComposeUiTest(480, 270) {
        var marked: Modifier? = null
        setContent { marked = Modifier.tvPageTop() }
        assertSame(Modifier, marked)
    }

    @Test
    fun `the scroll distance is Compose's own for focus`() {
        assertEquals(0f, scrollDistance(offset = 10f, size = 20f, containerSize = 100f), "already shows")
        assertEquals(-10f, scrollDistance(offset = -10f, size = 20f, containerSize = 100f), "to the top edge")
        assertEquals(20f, scrollDistance(offset = 100f, size = 20f, containerSize = 100f), "to the bottom edge")
        assertEquals(0f, scrollDistance(offset = -10f, size = 200f, containerSize = 100f), "larger than the view")
    }

    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
    }

    private fun ComposeUiTest.focusedShowsWhole(): Boolean {
        val item = onAllNodes(isFocused()).fetchSemanticsNodes().single().boundsInRoot
        val list = onNodeWithTag(LIST).fetchSemanticsNode().boundsInRoot
        return item.top >= list.top && item.bottom <= list.bottom
    }

    private companion object {
        const val LIST = "list"
        const val TOP = "top"
    }
}
