package quay.ui.shared.connect

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.SendConnectCommandInputBody
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class ConnectOverlayTest {
    private val t0 = Instant.parse("2026-12-15T20:00:00Z")

    private fun device(id: String, name: String, kind: ConnectDevice.Kind, playback: ConnectPlayback? = null) =
        ConnectDevice(
            active = playback != null,
            canPlay = true,
            connectedAt = t0,
            id = id,
            kind = kind,
            name = name,
            updatedAt = t0,
            playback = playback,
        )

    private val arrival = ConnectPlayback(
        durationSeconds = 6960.0,
        paused = false,
        positionSeconds = 600.0,
        title = "Arrival",
        subtitle = "S1 E2 · Pilot",
        titleId = "0195a000-0000-7000-8000-000000000001",
        videoId = "0195a000-0000-7000-8000-000000000002",
    )

    @Test
    fun `the mini player controls the device that plays and opens into the controller`() =
        runDesktopComposeUiTest(420, 860) {
            val server = FakeConnectServer()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val connect = QuayConnect(ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE), server, scope)
            val host = ConnectHost(connect)
            connect.start()
            server.events.trySend(ConnectEvent.Online)
            server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("tv", "Living room", ConnectDevice.Kind.TV, arrival),
                        device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                    ),
                ),
            )
            setContent {
                MaterialTheme(darkColorScheme()) {
                    Box(Modifier.size(420.dp, 860.dp)) {
                        ConnectOverlay(host, store = null, wide = false, barBottom = 80.dp)
                    }
                }
            }

            // The bar shows what the TV plays, the episode beside the title, and where.
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Arrival").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Living room").assertExists()
            val title = onNodeWithText("Arrival", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val episode = onNodeWithText("S1 E2 · Pilot", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(episode.left >= title.right, "the episode follows the title: $title, $episode")
            assertTrue(abs(episode.bottom - title.bottom) < 4f, "on the same line: $title, $episode")
            // One control on the bar: play/pause. The way to the devices is the controller.
            onNodeWithContentDescription("Quay Connect").assertDoesNotExist()

            // Pause from the bar: the command goes to the TV and the bar shows it at once.
            onNodeWithContentDescription("Pause").performClick()
            waitUntil(timeoutMillis = 3_000) {
                server.sent.any {
                    it.second.action ==
                        SendConnectCommandInputBody.Action.PAUSE
                }
            }
            assertEquals("tv", server.sent.last().first)
            onNodeWithContentDescription("Play").assertExists()

            // A tap on the bar opens the controller.
            onNodeWithText("Arrival").performClick()
            waitUntil(timeoutMillis = 3_000) { host.sheet.progress >= 1f }
            onNodeWithText("Playing on Living room").assertExists()
            onNodeWithText("Devices").assertExists()

            // Seek forward 30 s from the controller.
            onNodeWithContentDescription("Forward 30 seconds").performClick()
            waitUntil(timeoutMillis = 3_000) {
                server.sent.any {
                    it.second.action ==
                        SendConnectCommandInputBody.Action.SEEK
                }
            }
            // 30 s past where it was paused, a moment after the bar first showed 600.
            val seek = server.sent.last { it.second.action == SendConnectCommandInputBody.Action.SEEK }.second
            assertTrue(seek.positionSeconds!! in 630.0..632.0, "seeked to ${seek.positionSeconds}")

            // Picking this phone moves playback here.
            onNodeWithText("Pixel").performClick()
            waitUntil(timeoutMillis = 3_000) { server.activated == listOf("phone") }

            // Collapsing returns to the bar.
            onNodeWithContentDescription("Collapse").performClick()
            waitUntil(timeoutMillis = 3_000) { host.sheet.progress <= 0f }
            scope.cancel()
        }

    @Test
    fun `nothing shows on a phone while no other device plays`() = runDesktopComposeUiTest(420, 860) {
        val server = FakeConnectServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val connect = QuayConnect(ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE), server, scope)
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ),
            ),
        )
        setContent {
            MaterialTheme(darkColorScheme()) {
                Box(Modifier.size(420.dp, 860.dp)) {
                    ConnectOverlay(ConnectHost(connect), store = null, wide = false)
                }
            }
        }
        waitUntil(timeoutMillis = 3_000) { connect.devices.value.size == 2 }
        waitForIdle()
        onNodeWithContentDescription("Play").assertDoesNotExist()
        onNodeWithContentDescription("Pause").assertDoesNotExist()
        scope.cancel()
    }

    /** The phone's controller, open, with [extra] more idle devices in its list. */
    private fun ComposeUiTest.openController(extra: Int = 0): Pair<ConnectHost, CoroutineScope> {
        val server = FakeConnectServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val connect = QuayConnect(ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE), server, scope)
        val host = ConnectHost(connect)
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        val others = List(extra) { device("d$it", "Device $it", ConnectDevice.Kind.WEB) }
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV, arrival),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ) + others,
            ),
        )
        setContent {
            MaterialTheme(darkColorScheme()) {
                Box(Modifier.size(420.dp, 860.dp)) {
                    ConnectOverlay(host, store = null, wide = false, barBottom = 80.dp)
                }
            }
        }
        waitUntil(timeoutMillis = 3_000) { connect.devices.value.size == 2 + extra }
        host.sheet.expand()
        waitUntil(timeoutMillis = 3_000) { host.sheet.progress >= 1f && !host.sheet.springing }
        return host to scope
    }

    @Test
    fun `dragging down anywhere on the phone's controller collapses it`() = runDesktopComposeUiTest(420, 860) {
        // On the cover and title, inside the scrolling content, not on a handle.
        val (host, scope) = openController()
        val title = onAllNodesWithText("Arrival").fetchSemanticsNodes().last().boundsInRoot
        onRoot().performTouchInput {
            swipeDown(startY = title.center.y, endY = title.center.y + 420f, durationMillis = 200)
        }
        waitUntil(timeoutMillis = 3_000) { host.sheet.progress <= 0f && !host.sheet.springing }

        // And on the header, beside its Collapse button.
        host.sheet.expand()
        waitUntil(timeoutMillis = 3_000) { host.sheet.progress >= 1f && !host.sheet.springing }
        onRoot().performTouchInput { swipeDown(startY = 30f, endY = 450f, durationMillis = 200) }
        waitUntil(timeoutMillis = 3_000) { host.sheet.progress <= 0f && !host.sheet.springing }
        scope.cancel()
    }

    @Test
    fun `the controller's list scrolls back first, and only a pull past its top collapses it`() =
        runDesktopComposeUiTest(420, 860) {
            val (host, scope) = openController(extra = 14)
            // Scroll the list down, then pull back down by less than it scrolled: the list scrolls, the sheet stays.
            onRoot().performTouchInput { swipeUp(startY = 760f, endY = 360f, durationMillis = 600) }
            waitForIdle()
            val scrolled = onNodeWithText("Devices").fetchSemanticsNode().boundsInRoot.top
            onRoot().performTouchInput { swipeDown(startY = 360f, endY = 480f, durationMillis = 600) }
            waitForIdle()
            assertEquals(1f, host.sheet.progress, "a pull the list can still scroll leaves the sheet open")
            val back = onNodeWithText("Devices").fetchSemanticsNode().boundsInRoot.top
            assertTrue(back > scrolled + 60f, "the list scrolled back: $scrolled -> $back")

            // A long pull: the list reaches its top, then the rest of the pull collapses the sheet.
            onRoot().performTouchInput { swipeDown(startY = 200f, endY = 840f, durationMillis = 250) }
            waitUntil(timeoutMillis = 3_000) { host.sheet.progress <= 0f && !host.sheet.springing }
            scope.cancel()
        }
}
