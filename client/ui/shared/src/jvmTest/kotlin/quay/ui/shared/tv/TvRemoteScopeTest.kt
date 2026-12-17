package quay.ui.shared.tv

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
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

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
    }
}
