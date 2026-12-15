package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipe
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
import quay.ui.shared.QuayRail
import quay.ui.shared.ShellConnectOverlay
import quay.ui.theme.QuayTheme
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

    private class Fixture(val host: ConnectHost, val server: FakeConnectServer, val scope: CoroutineScope)

    /** The overlay on a phone ([wide] false) or a wide window, the TV playing [playback] unless it is null. */
    private fun ComposeUiTest.overlay(
        wide: Boolean,
        playback: ConnectPlayback? = arrival,
        extra: Int = 0,
        width: Int = if (wide) 1100 else 420,
        height: Int = if (wide) 800 else 860,
        shellInsets: WindowInsets? = null,
    ): Fixture {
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
                    device("tv", "Living room", ConnectDevice.Kind.TV, playback),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ) + others,
            ),
        )
        setContent {
            QuayTheme {
                Box(Modifier.size(width.dp, height.dp).background(MaterialTheme.colorScheme.background)) {
                    if (shellInsets != null) {
                        ShellConnectOverlay(host, store = null, wide = wide, insets = shellInsets)
                    } else {
                        ConnectOverlay(host, store = null, wide = wide, barBottom = 80.dp)
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 3_000) { connect.devices.value.size == 2 + extra }
        waitForIdle()
        return Fixture(host, server, scope)
    }

    private fun Fixture.sent(action: SendConnectCommandInputBody.Action) = server.sent.filter {
        it.second.action ==
            action
    }

    @Test
    fun `the app keeps the bar inside the safe area, clear of a cutout and the navigation bar`() {
        for (wide in listOf(true, false)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                // Landscape with the camera and the 3-button bar at the end; upright, a gesture bar below.
                val insets = if (wide) WindowInsets(right = 44.dp, bottom = 24.dp) else WindowInsets(bottom = 48.dp)
                val f = overlay(wide = wide, shellInsets = insets)
                val bar = onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
                if (wide) {
                    assertTrue(bar.right <= 1100.dp - 44.dp, "clear of the end cutout: $bar")
                    assertTrue(bar.bottom <= 800.dp - 24.dp, "clear of the navigation bar: $bar")
                    assertTrue(bar.left >= QuayRail.Width, "clear of the rail: $bar")
                } else {
                    assertTrue(bar.bottom <= 860.dp - 48.dp - 80.dp, "above the bottom bar on its inset: $bar")
                }
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `the phone's bar shows what plays and where, and opens into the controller`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            // The title with the episode beside it, the TV as the device, one play/pause and no Connect button.
            val title = onNodeWithText("Arrival", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val episode = onNodeWithText("S1 E2 · Pilot", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(episode.left >= title.right, "the episode follows the title: $title, $episode")
            assertTrue(abs(episode.bottom - title.bottom) < 4f, "on the same line: $title, $episode")
            onNodeWithText("Living room", useUnmergedTree = true).assertExists()
            onNodeWithContentDescription("Quay Connect").assertDoesNotExist()

            // Pause from the bar: the command goes to the TV and the bar shows it at once.
            onNodeWithContentDescription("Pause").performClick()
            waitUntil(timeoutMillis = 3_000) { f.sent(SendConnectCommandInputBody.Action.PAUSE).isNotEmpty() }
            assertEquals("tv", f.server.sent.last().first)
            onNodeWithContentDescription("Play").assertExists()

            // A tap on the bar (on its cover) opens the controller.
            onNodeWithTag(BAR_TAG).performTouchInput { click(Offset(30f, centerY)) }
            waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress >= 1f }
            onNodeWithText("Playing on Living room").assertExists()

            // Picking this phone in the controller moves playback here.
            onNodeWithText("Pixel").performClick()
            waitUntil(timeoutMillis = 3_000) { f.server.activated == listOf("phone") }
            onNodeWithContentDescription("Collapse").performClick()
            waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress <= 0f && !f.host.sheet.springing }
            f.scope.cancel()
        }

    @Test
    fun `an upward drag on the phone's bar opens the controller`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        onNodeWithTag(BAR_TAG).performTouchInput {
            swipeUp(startY = centerY, endY = centerY - 300f, durationMillis = 200)
        }
        waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress >= 1f && !f.host.sheet.springing }
        f.scope.cancel()
    }

    @Test
    fun `a slow drag up from the bar past where it hands over still settles open`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            val sheet = f.host.sheet
            // The bar sits at 708..772 and the sheet travels 708 px: two thirds of it, too slowly to fling.
            onRoot().performTouchInput {
                swipe(Offset(210f, 740f), Offset(210f, 270f), durationMillis = 2_500)
            }
            waitUntil(timeoutMillis = 3_000) { sheet.progress >= 1f && !sheet.springing && !sheet.dragging }
            f.scope.cancel()
        }

    @Test
    fun `a bar drag whose handler goes away mid-gesture still ends, so the controller settles`() =
        runDesktopComposeUiTest(400, 400) {
            var attached by mutableStateOf(true)
            val ended = mutableListOf<Float>()
            val gestures = BarGestures(
                onSeekStart = {},
                onSeek = {},
                onSeekEnd = {},
                onVertical = {},
                onVerticalEnd = { ended += it },
            )
            setContent {
                Box(
                    Modifier.size(400.dp).testTag("pad")
                        .then(if (attached) Modifier.barGestures { gestures } else Modifier),
                )
            }
            onNodeWithTag("pad").performTouchInput {
                down(center)
                repeat(10) { moveBy(Offset(0f, -10f)) }
            }
            // The handler leaves while the finger is still down: it still hands the drag back, once.
            attached = false
            waitForIdle()
            assertEquals(1, ended.size)
        }

    @Test
    fun `a seek let go while the bar slides away after playback ended seeks nothing`() =
        runDesktopComposeUiTest(1100, 800) {
            val f = overlay(wide = true)
            onNodeWithTag(BAR_TAG).performTouchInput {
                down(center)
                repeat(10) { moveBy(Offset(12f, 0f)) }
            }
            // Mid-drag the TV stops; the bar is still on its way out when the finger lifts.
            mainClock.autoAdvance = false
            f.server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("tv", "Living room", ConnectDevice.Kind.TV),
                        device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                    ),
                ),
            )
            waitUntil(timeoutMillis = 3_000) { f.host.connect.nowPlaying() == null }
            repeat(2) { mainClock.advanceTimeByFrame() }
            onNodeWithTag(BAR_TAG).assertExists()
            onNodeWithTag(BAR_TAG).performTouchInput { up() }
            mainClock.autoAdvance = true
            waitForIdle()
            assertTrue(f.sent(SendConnectCommandInputBody.Action.SEEK).isEmpty(), "seeked ${f.server.sent}")
            f.scope.cancel()
        }

    @Test
    fun `a seek let go after the device moved to another episode seeks nothing`() = runDesktopComposeUiTest(1100, 800) {
        val f = overlay(wide = true)
        onNodeWithTag(BAR_TAG).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(12f, 0f)) }
        }
        // Mid-drag the TV moves on to the next episode.
        val next = arrival.copy(videoId = "0195a000-0000-7000-8000-000000000003", subtitle = "S1 E3 · Next")
        f.server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV, next),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ),
            ),
        )
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithText("S1 E3 · Next", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(BAR_TAG).performTouchInput { up() }
        waitForIdle()
        assertTrue(f.sent(SendConnectCommandInputBody.Action.SEEK).isEmpty(), "seeked ${f.server.sent}")
        f.scope.cancel()
    }

    @Test
    fun `the device menu closes when the bar takes over, and only one ever opens`() =
        runDesktopComposeUiTest(1100, 800) {
            val f = overlay(wide = true, playback = null)
            onNodeWithTag(CHIP_TAG).performClick()
            waitUntil(timeoutMillis = 3_000) {
                onAllNodesWithText("Ready to play", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            // Something starts on the TV while the menu is open: the bar arrives and the menu closes.
            f.server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("tv", "Living room", ConnectDevice.Kind.TV, arrival),
                        device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                    ),
                ),
            )
            waitUntil(timeoutMillis = 3_000) { !f.host.menuOpen }
            waitUntil(timeoutMillis = 3_000) {
                onAllNodesWithText("This device", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            // Opened again from the bar, there is one menu, not one per chip.
            onNodeWithTag(CHIP_TAG).performClick()
            waitUntil(timeoutMillis = 3_000) {
                onAllNodesWithText("This device", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
            assertEquals(1, onAllNodesWithText("This device", useUnmergedTree = true).fetchSemanticsNodes().size)
            f.scope.cancel()
        }

    @Test
    fun `dragging sideways on the bar seeks once, to where the fill was let go`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide)
                val bar = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
                // A quarter of the bar to the right, slowly, with a little vertical wobble the axis lock ignores.
                onNodeWithTag(BAR_TAG).performTouchInput {
                    swipe(Offset(width * 0.5f, centerY), Offset(width * 0.75f, centerY + 6f), durationMillis = 400)
                }
                waitUntil(timeoutMillis = 3_000) { f.sent(SendConnectCommandInputBody.Action.SEEK).isNotEmpty() }
                waitForIdle()
                val seeks = f.sent(SendConnectCommandInputBody.Action.SEEK)
                assertEquals(1, seeks.size, "one seek on release, not one per move")
                assertEquals("tv", seeks.single().first)
                // Playback stood at 600 s of 6960 s; a quarter of the bar is 1740 s more.
                val position = seeks.single().second.positionSeconds!!
                assertTrue(position in 2300.0..2400.0, "seeked to $position on a ${bar.width} px bar")
                assertEquals(0f, f.host.sheet.progress, "a sideways drag leaves the controller closed")
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `the device dropdown lists every device and moves playback to the one picked`() =
        runDesktopComposeUiTest(1100, 800) {
            // With nothing playing elsewhere a wide window shows only the dropdown.
            val f = overlay(wide = true, playback = null)
            onNodeWithTag(BAR_TAG).assertDoesNotExist()
            onNodeWithTag(CHIP_TAG).performClick()
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithText("Living room").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Ready to play", useUnmergedTree = true).assertExists()
            onAllNodesWithText("Living room").fetchSemanticsNodes().size.let {
                onAllNodesWithText("Living room")[it - 1]
            }.performClick()
            waitUntil(timeoutMillis = 3_000) { f.server.activated == listOf("tv") }
            waitUntil(timeoutMillis = 3_000) { !f.host.menuOpen }
            f.scope.cancel()
        }

    @Test
    fun `inside the bar the dropdown shows the device that plays and switches it`() =
        runDesktopComposeUiTest(1100, 800) {
            val f = overlay(wide = true)
            onNodeWithTag(CHIP_TAG).performClick()
            waitUntil(timeoutMillis = 3_000) {
                onAllNodesWithText("This device", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Arrival · S1 E2 · Pilot", useUnmergedTree = true).assertExists()
            onAllNodesWithText("Pixel").fetchSemanticsNodes().size.let {
                onAllNodesWithText("Pixel")[it - 1]
            }.performClick()
            waitUntil(timeoutMillis = 3_000) { f.server.activated == listOf("phone") }
            // Wide windows never grow the bar into a controller.
            assertEquals(0f, f.host.sheet.progress)
            f.scope.cancel()
        }

    @Test
    fun `hovering paints its state layer inside the rounded shape only`() {
        for (wide in listOf(true, false)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide, playback = if (wide) null else arrival)
                val tag = if (wide) CHIP_TAG else BAR_TAG
                val node = onNodeWithTag(tag)
                val bounds = node.fetchSemanticsNode().boundsInRoot
                val before = onRoot().captureToImage().toPixelMap()
                node.performMouseInput { moveTo(center) }
                waitForIdle()
                val after = onRoot().captureToImage().toPixelMap()
                // The hover shows inside...
                val mid = bounds.center
                assertTrue(
                    before[mid.x.toInt(), (bounds.top + 3).toInt()] != after[mid.x.toInt(), (bounds.top + 3).toInt()] ||
                        before[(bounds.left + bounds.width * 0.4f).toInt(), mid.y.toInt()] !=
                        after[(bounds.left + bounds.width * 0.4f).toInt(), mid.y.toInt()],
                    "$tag: no hover state layer",
                )
                // ...and never past the rounded corners.
                for (corner in corners(bounds)) {
                    val x = corner.x.toInt().coerceIn(0, after.width - 1)
                    val y = corner.y.toInt().coerceIn(0, after.height - 1)
                    assertEquals(before[x, y], after[x, y], "$tag: the hover spilled past its corner at $corner")
                }
                f.scope.cancel()
            }
        }
    }

    /** A pixel just inside each corner of [r]'s bounding box, outside any rounding of 8 px or more. */
    private fun corners(r: Rect) = listOf(
        Offset(r.left + 1, r.top + 1),
        Offset(r.right - 2, r.top + 1),
        Offset(r.left + 1, r.bottom - 2),
        Offset(r.right - 2, r.bottom - 2),
    )

    @Test
    fun `nothing shows on a phone while no other device plays`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, playback = null)
        onNodeWithTag(BAR_TAG).assertDoesNotExist()
        onNodeWithTag(CHIP_TAG).assertDoesNotExist()
        f.scope.cancel()
    }

    /** The phone's controller, open, with [extra] more idle devices in its list. */
    private fun ComposeUiTest.openController(extra: Int = 0): Fixture {
        val f = overlay(wide = false, extra = extra)
        f.host.sheet.expand()
        waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress >= 1f && !f.host.sheet.springing }
        return f
    }

    @Test
    fun `dragging down anywhere on the phone's controller collapses it`() = runDesktopComposeUiTest(420, 860) {
        // On the cover and title, inside the scrolling content, not on a handle.
        val f = openController()
        val title = onAllNodesWithText("Arrival").fetchSemanticsNodes().last().boundsInRoot
        onRoot().performTouchInput {
            swipeDown(startY = title.center.y, endY = title.center.y + 420f, durationMillis = 200)
        }
        waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress <= 0f && !f.host.sheet.springing }

        // And on the header, beside its Collapse button.
        f.host.sheet.expand()
        waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress >= 1f && !f.host.sheet.springing }
        onRoot().performTouchInput { swipeDown(startY = 30f, endY = 450f, durationMillis = 200) }
        waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress <= 0f && !f.host.sheet.springing }
        f.scope.cancel()
    }

    @Test
    fun `the controller's list scrolls back first, and only a pull past its top collapses it`() =
        runDesktopComposeUiTest(420, 860) {
            val f = openController(extra = 14)
            // Scroll the list down, then pull back down by less than it scrolled: the list scrolls, the sheet stays.
            onRoot().performTouchInput { swipeUp(startY = 760f, endY = 360f, durationMillis = 600) }
            waitForIdle()
            val scrolled = onNodeWithText("Devices").fetchSemanticsNode().boundsInRoot.top
            onRoot().performTouchInput { swipeDown(startY = 360f, endY = 480f, durationMillis = 600) }
            waitForIdle()
            assertEquals(1f, f.host.sheet.progress, "a pull the list can still scroll leaves the sheet open")
            val back = onNodeWithText("Devices").fetchSemanticsNode().boundsInRoot.top
            assertTrue(back > scrolled + 60f, "the list scrolled back: $scrolled -> $back")

            // A long pull: the list reaches its top, then the rest of the pull collapses the sheet.
            onRoot().performTouchInput { swipeDown(startY = 200f, endY = 840f, durationMillis = 250) }
            waitUntil(timeoutMillis = 3_000) { f.host.sheet.progress <= 0f && !f.host.sheet.springing }
            f.scope.cancel()
        }

    @Test
    fun `the controller follows the finger one to one`() = runDesktopComposeUiTest(420, 860) {
        val f = openController()
        val sheet = f.host.sheet
        // Mid-drag, no spring: 200 px of an extent of (bar top - 0) moves it by exactly that share.
        sheet.drag(200f, 1000f)
        assertEquals(0.8f, sheet.progress, 0.001f)
        sheet.drag(-100f, 1000f)
        assertEquals(0.9f, sheet.progress, 0.001f)
        sheet.release(0f, 1000f)
        waitUntil(timeoutMillis = 3_000) { sheet.progress >= 1f && !sheet.springing }
        f.scope.cancel()
    }
}
