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
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.cancel
import quay.api.connect.ConnectEvent
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ReportReceiversInputBody
import quay.api.generated.models.SendConnectCommandInputBody
import quay.ui.shared.PlaybackRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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

    @Test
    fun `the player's Connect card lists exactly what the open bar lists`() = runDesktopComposeUiTest(1100, 800) {
        val cast = FakeCast(KITCHEN, BEDROOM)
        val f = overlay(wide = true, cast = cast, tvReceivers = listOf(DEN, KITCHEN_ON_TV), panel = true)
        open(f)
        val bar = rows(DEVICES_TAG)
        val panel = rows(PANEL_TAG)
        assertEquals(bar, panel)
        assertEquals(
            listOf(
                Row("Living room | Arrival · S1 E2 · Pilot", selected = true),
                Row("Pixel | This device", selected = false),
                Row("Cast to", selected = null),
                Row("Kitchen TV | Google Cast", selected = false),
                Row("Bedroom speaker | Casting from this device", selected = true),
                Row("Den Apple TV | Through Living room", selected = false),
            ),
            panel,
            "the Quay devices, then this device's receivers, then the TV's it does not reach itself",
        )
        f.scope.cancel()
    }

    @Test
    fun `picking in the player's Connect card does what picking in the bar does, then closes it`() =
        runDesktopComposeUiTest(1100, 800) {
            val cast = FakeCast(KITCHEN)
            val f = overlay(
                wide = true,
                playback = null,
                remembered = "tv",
                cast = cast,
                tvReceivers = listOf(DEN),
                panel = true,
            )
            inPanel("Pixel").performClick()
            waitUntil(timeoutMillis = 3_000) { f.closes.get() == 1 }
            assertEquals("phone", f.host.connect.remembered.value, "with nothing playing, a pick only selects")
            inPanel("Pixel").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))

            inPanel("Kitchen TV").performClick()
            waitUntil(timeoutMillis = 3_000) { f.closes.get() == 2 }
            assertEquals(listOf("kitchen"), cast.picked)

            inPanel("Den Apple TV").performClick()
            waitUntil(timeoutMillis = 3_000) { f.closes.get() == 3 && f.server.sent.isNotEmpty() }
            val (target, command) = f.server.sent.single()
            assertEquals("tv", target)
            assertEquals(SendConnectCommandInputBody.Action.CAST, command.action)
            assertEquals("den", command.receiverId)
            assertEquals("tv", f.host.connect.remembered.value, "what plays next goes to the TV, which casts it")
            assertTrue(!f.host.expanded, "the bar stays shut")
            f.scope.cancel()
        }

    @Test
    fun `a receiver only another device reaches is cast to through it, which routes what it plays there`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false, cast = null, tvReceivers = listOf(DEN), tvCasting = null)
            open(f)
            onNodeWithText("Den Apple TV").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
            onNodeWithText("Den Apple TV").performClick()
            awaitClosed(f)
            waitUntil(timeoutMillis = 3_000) { f.server.sent.isNotEmpty() }
            val command = f.server.sent.single().second
            assertEquals("den", command.receiverId)
            // The TV plays it already: it routes its own player there rather than being sent the video again.
            assertNull(command.media, "the TV is not sent what it plays")
            f.scope.cancel()
        }

    @Test
    fun `a receiver another device casts to shows selected, and one this device reaches shows once, as its own`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(
                wide = false,
                cast = FakeCast(KITCHEN),
                tvReceivers = listOf(KITCHEN_ON_TV, DEN),
                tvCasting = "den",
            )
            open(f)
            onNodeWithText("Den Apple TV").assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            onNodeWithText("Casting from Living room", useUnmergedTree = true).assertExists()
            assertEquals(1, onAllNodesWithText("Kitchen TV").fetchSemanticsNodes().size)
            onNodeWithText("Kitchen TV").performClick()
            awaitClosed(f)
            assertTrue(f.server.sent.isEmpty(), "its own receiver is cast to from here: ${f.server.sent}")
            f.scope.cancel()
        }

    @Test
    fun `this device offers what it reaches and casts there for another device's pick`() =
        runDesktopComposeUiTest(420, 860) {
            val cast = FakeCast(KITCHEN)
            cast.sharing = SharedReceivers(listOf(KITCHEN_ON_TV))
            val f = overlay(wide = false, cast = cast)
            waitUntil(timeoutMillis = 3_000) { f.server.receivers.isNotEmpty() }
            assertEquals("phone" to ReportReceiversInputBody(listOf(KITCHEN_ON_TV)), f.server.receivers.last())
            cast.sharing = SharedReceivers(listOf(KITCHEN_ON_TV), casting = "kitchen")
            waitUntil(timeoutMillis = 3_000) { f.server.receivers.last().second.casting == "kitchen" }

            f.host.connect.receiver = NoReceiver
            f.server.events.trySend(
                ConnectEvent.Command(ConnectCommand(ConnectCommand.Action.CAST, "1", receiverId = "kitchen")),
            )
            waitUntil(timeoutMillis = 3_000) { cast.castTo.isNotEmpty() }
            assertEquals(listOf("kitchen"), cast.castTo)
            f.scope.cancel()
        }

    /** One row of a device list: its texts, joined, and whether it is selected (null for a header). */
    private data class Row(val text: String, val selected: Boolean?)

    /** The rows of the device list inside the node tagged [within]: the open bar's or the player's card. */
    private fun ComposeUiTest.rows(within: String): List<Row> {
        val list = onNode(hasTestTag(PICK_LIST_TAG) and hasAnyAncestor(hasTestTag(within))).fetchSemanticsNode()
        fun SemanticsNode.flatten(): List<SemanticsNode> = listOf(this) + children.flatMap { it.flatten() }
        return list.flatten().mapNotNull { node ->
            val text = node.config.getOrNull(SemanticsProperties.Text) ?: return@mapNotNull null
            Row(text.joinToString(" | ") { it.text }, node.config.getOrNull(SemanticsProperties.Selected))
        }
    }

    private fun ComposeUiTest.inPanel(text: String) = onNode(hasText(text) and hasAnyAncestor(hasTestTag(PANEL_TAG)))

    private object NoReceiver : ConnectReceiver {
        override fun play(request: PlaybackRequest) = Unit
        override fun pause() = Unit
        override fun resume() = Unit
        override fun seek(positionSeconds: Double) = Unit
        override fun stop() = Unit
    }

    /**
     * Lists [targets]; counts how many lists look for receivers and remembers what was picked. Offers [sharing] to
     * the other devices and notes what they cast to through it ([castTo]).
     */
    private class FakeCast(vararg val targets: CastTarget) : ConnectCastTargets {
        var looking = 0
        val picked = mutableListOf<String>()
        var connected by mutableStateOf(false)
        var sharing by mutableStateOf(SharedReceivers())
        val castTo = mutableListOf<String>()

        @Composable
        override fun shared() = sharing

        override fun castTo(receiverId: String, playsNext: Boolean): Boolean {
            castTo += receiverId
            return true
        }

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
        val KITCHEN =
            CastTarget(
                "kitchen",
                "Kitchen TV",
                "Google Cast",
                Icons.Rounded.Cast,
                kind = ConnectCastReceiver.Kind.CHROMECAST,
            )

        /** The same Chromecast as [KITCHEN], as the TV, which reaches it too, lists it. */
        val KITCHEN_ON_TV =
            ConnectCastReceiver(id = "kitchen", kind = ConnectCastReceiver.Kind.CHROMECAST, name = "Kitchen TV")

        /** An Apple TV only the TV reaches. */
        val DEN = ConnectCastReceiver(id = "den", kind = ConnectCastReceiver.Kind.AIRPLAY, name = "Den Apple TV")
        val BEDROOM = CastTarget(
            "bedroom",
            "Bedroom speaker",
            "Casting from this device",
            Icons.Rounded.CastConnected,
            selected = true,
        )
    }
}
