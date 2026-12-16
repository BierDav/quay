package quay.ui.shared.connect

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The open bar's own section for what else this device can cast to, below the profile's Quay devices. */
@OptIn(ExperimentalTestApi::class)
internal class ConnectCastSectionTest : ConnectOverlayHarness() {
    @Test
    fun `the open bar lists cast targets in a section of their own, below the Quay devices`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val cast = FakeCast(KITCHEN, BEDROOM)
                val f = overlay(wide, cast = cast)
                assertTrue(!exists(CAST_TAG), "no section while the bar is closed")
                assertEquals(0, cast.looking, "nothing looks for receivers while the bar is closed")
                open(f)
                assertEquals(1, cast.looking, "receivers are looked for while the list shows")
                val header = onNodeWithText("Cast to").assertExists()
                    .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
                    .fetchSemanticsNode().boundsInRoot
                // The Quay devices come first; the header and the receivers below them.
                val pixel = onAllNodesWithText("Pixel").onLast().fetchSemanticsNode().boundsInRoot
                val kitchen = onNodeWithText("Kitchen TV").fetchSemanticsNode().boundsInRoot
                assertTrue(pixel.bottom <= header.top && header.bottom <= kitchen.top, "$pixel, $header, $kitchen")
                onNodeWithText("Bedroom speaker").assertExists()
                onNodeWithText("Casting from this device", useUnmergedTree = true).assertExists()
                onNodeWithText(
                    "Bedroom speaker",
                ).assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
                onNodeWithText("Kitchen TV").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
                tapCover()
                awaitClosed(f)
                waitUntil(timeoutMillis = 3_000) { cast.looking == 0 }
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `casting makes this device the one to watch on until it stops, a pick alone does not`() =
        runDesktopComposeUiTest(420, 860) {
            val cast = FakeCast(KITCHEN, BEDROOM)
            val f = overlay(wide = false, playback = null, remembered = "tv", cast = cast)
            open(f)
            onNodeWithText("Kitchen TV").performClick()
            awaitClosed(f)
            assertEquals(listOf("kitchen"), cast.picked)
            assertEquals("tv", f.host.connect.remembered.value, "the picker may yet be dismissed")

            cast.connected = true
            waitUntil(timeoutMillis = 3_000) { f.host.connect.selected()?.id == "phone" }
            assertEquals("tv", f.host.connect.remembered.value, "casting is not remembered")
            cast.connected = false
            waitUntil(timeoutMillis = 3_000) { f.host.connect.selected()?.id == "tv" }
            assertTrue(f.server.activated.isEmpty() && f.server.sent.isEmpty(), "sent ${f.server.sent}")
            f.scope.cancel()
        }

    @Test
    fun `picking the target it casts to shows its controls and leaves the device to watch on`() =
        runDesktopComposeUiTest(420, 860) {
            val cast = FakeCast(KITCHEN, BEDROOM)
            val f = overlay(wide = false, playback = null, remembered = "tv", cast = cast)
            open(f)
            onNodeWithText("Bedroom speaker").performClick()
            awaitClosed(f)
            assertEquals(listOf("bedroom"), cast.picked)
            assertEquals("tv", f.host.connect.remembered.value)
            f.scope.cancel()
        }

    @Test
    fun `casting while another device plays moves nothing`() = runDesktopComposeUiTest(420, 860) {
        val cast = FakeCast(KITCHEN)
        val f = overlay(wide = false, cast = cast)
        open(f)
        onNodeWithText("Kitchen TV").performClick()
        awaitClosed(f)
        assertEquals(listOf("kitchen"), cast.picked)
        cast.connected = true
        waitForIdle()
        assertEquals("tv", f.host.connect.selected()?.id)
        assertTrue(f.server.activated.isEmpty() && f.server.sent.isEmpty(), "sent ${f.server.sent}")
        f.scope.cancel()
    }

    @Test
    fun `without anything to cast to there is no section`() {
        for (cast in listOf(null, FakeCast())) {
            runDesktopComposeUiTest(420, 860) {
                val f = overlay(wide = false, cast = cast)
                open(f)
                assertTrue(!exists(CAST_TAG), "no cast section with $cast")
                assertTrue(onAllNodesWithText("Cast to").fetchSemanticsNodes().isEmpty())
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `the shell passes the cast targets on to the bar`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, shellInsets = WindowInsets(0), cast = FakeCast(KITCHEN))
        open(f)
        onNodeWithText("Kitchen TV").assertExists()
        f.scope.cancel()
    }

    /** Lists [targets]; counts how many lists look for receivers and remembers what was picked. */
    private class FakeCast(vararg val targets: CastTarget) : ConnectCastTargets {
        var looking = 0
        val picked = mutableListOf<String>()
        var connected by mutableStateOf(false)

        @Composable
        override fun casting() = connected

        @Composable
        override fun targets(): List<CastTarget> {
            DisposableEffect(Unit) {
                looking++
                onDispose { looking-- }
            }
            return targets.toList()
        }

        override fun pick(target: CastTarget) {
            picked += target.id
        }

        override fun toString() = "FakeCast(${targets.size})"
    }

    private companion object {
        val KITCHEN = CastTarget("kitchen", "Kitchen TV", "Google Cast", Icons.Rounded.Cast)
        val BEDROOM = CastTarget(
            "bedroom",
            "Bedroom speaker",
            "Casting from this device",
            Icons.Rounded.CastConnected,
            selected = true,
        )
    }
}
