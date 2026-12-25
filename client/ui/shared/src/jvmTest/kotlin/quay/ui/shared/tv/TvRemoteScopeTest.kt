package quay.ui.shared.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class TvRemoteScopeTest {
    @Test
    fun `a screen on a TV takes Up and Down before they move focus`() = runDesktopComposeUiTest(480, 270) {
        var claim = true
        var taken = 0
        setContent {
            TvRemoteScope(TvRemote(), onExit = {}) {
                TvVerticalKeys { claim.also { if (it) taken++ } }
                Column {
                    Button(onClick = {}) { Text("Above") }
                    Button(onClick = {}) { Text("Below") }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Above" }
        press(Key.DirectionDown)
        assertEquals(1, taken)
        assertEquals("Above", focusedLabel(), "the screen took Down, so focus stays")
        claim = false
        press(Key.DirectionDown)
        assertEquals("Below", focusedLabel(), "the screen let Down go, so focus moves")
    }

    @Test
    fun `the ring goes around a focused item, but not one that shows its focus itself`() =
        runDesktopComposeUiTest(480, 270) {
            setContent {
                TvRemoteScope(TvRemote(), onExit = {}) {
                    Column(
                        Modifier.fillMaxSize().background(Color.Black).padding(40.dp),
                        verticalArrangement = Arrangement.spacedBy(40.dp),
                    ) {
                        Box(Modifier.size(80.dp, 40.dp).semantics { contentDescription = "Ringed" }.focusable())
                        Box(
                            Modifier.size(80.dp, 40.dp).tvShowsOwnFocus().semantics { contentDescription = "Own" }
                                .focusable(),
                        )
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { focusedDescription() == "Ringed" && ringBesideFocus() }
            press(Key.DirectionDown)
            assertEquals("Own", focusedDescription())
            waitUntil(timeoutMillis = 5_000) { !ringBesideFocus() }
        }

    @Test
    fun `pages of their own get the keys first, keep focus where they put it, and have no ring`() =
        runDesktopComposeUiTest(480, 270) {
            val seen = mutableListOf<Key>()
            var claim = true
            setContent {
                TvRemoteScope(TvRemote(), onExit = {}) {
                    TvOwnPages {
                        assertEquals(false, LocalTvMode.current)
                        assertEquals(null, LocalTvRemote.current)
                        Column(
                            Modifier.fillMaxSize().background(Color.Black).padding(40.dp),
                            verticalArrangement = Arrangement.spacedBy(40.dp),
                        ) {
                            for (name in listOf("First", "Second")) {
                                Box(
                                    Modifier.size(80.dp, 40.dp)
                                        .onKeyEvent {
                                            if (it.type == KeyEventType.KeyDown) seen += it.key
                                            claim
                                        }
                                        .semantics { contentDescription = name }.focusable(),
                                )
                            }
                        }
                    }
                }
            }
            mainClock.advanceTimeBy(1_000)
            assertEquals("", focusedDescription(), "nothing takes focus by itself")
            press(Key.DirectionDown)
            assertEquals("First", focusedDescription(), "an arrow key leads in")
            press(Key.DirectionDown)
            assertEquals(listOf(Key.DirectionDown), seen.toList())
            assertEquals("First", focusedDescription(), "the item took Down, so focus stays")
            claim = false
            press(Key.DirectionDown)
            assertEquals("Second", focusedDescription(), "the item let Down go, so focus moves")
            mainClock.advanceTimeBy(1_000)
            assertEquals(false, ringBesideFocus())
        }

    @Test
    fun `a shared page inside pages of their own takes arrow keys while it is on its way in`() =
        runDesktopComposeUiTest(480, 270) {
            var settled by mutableStateOf(false)
            setContent {
                TvRemoteScope(TvRemote(), onExit = {}) {
                    TvOwnPages {
                        TvPageFocus(settled = settled, holdsFocus = true) {
                            Column {
                                Button(onClick = {}) { Text("Above") }
                                Button(onClick = {}) { Text("Below") }
                            }
                        }
                    }
                }
            }
            waitForIdle()
            press(Key.DirectionDown)
            assertEquals("Above", focusedLabel(), "an arrow key leads in, although the page is not at rest")
            press(Key.DirectionDown)
            assertEquals("Below", focusedLabel())
            settled = true
            waitForIdle()
            press(Key.DirectionUp)
            assertEquals("Above", focusedLabel(), "and nothing changes once it is")
        }

    /** Whether the ring's line runs just left of the focused item. */
    private fun ComposeUiTest.ringBesideFocus(): Boolean {
        val bounds = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.boundsInRoot ?: return false
        val x = bounds.left - with(density) { 5.dp.toPx() }
        return onRoot().captureToImage().toPixelMap()[x.toInt(), bounds.center.y.toInt()].luminance() > 0.8f
    }

    private fun ComposeUiTest.focusedDescription(): String = onAllNodes(isFocused()).fetchSemanticsNodes()
        .firstOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
    }
}
