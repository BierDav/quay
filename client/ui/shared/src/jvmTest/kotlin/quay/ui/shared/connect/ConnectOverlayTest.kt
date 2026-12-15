package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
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
import androidx.compose.ui.unit.width
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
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
        back: NavigationEventInput? = null,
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
            WithBackInput(back) {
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
        }
        waitUntil(timeoutMillis = 3_000) { connect.devices.value.size == 2 + extra }
        waitForIdle()
        return Fixture(host, server, scope)
    }

    private fun Fixture.sent(action: SendConnectCommandInputBody.Action) = server.sent.filter {
        it.second.action ==
            action
    }

    /** Taps the bar on its cover, which opens or closes it. */
    private fun ComposeUiTest.tapCover() = onNodeWithTag(BAR_TAG).performTouchInput { click(Offset(30f, centerY)) }

    private fun ComposeUiTest.exists(tag: String) =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Opens the bar with a tap and waits until it has grown into the list. */
    private fun ComposeUiTest.open(f: Fixture) {
        tapCover()
        waitUntil(timeoutMillis = 3_000) { f.host.expanded && exists(DEVICES_TAG) }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitClosed(f: Fixture) {
        waitUntil(timeoutMillis = 3_000) { !f.host.expanded }
        waitForIdle()
        assertTrue(!exists(DEVICES_TAG), "the list folded away")
    }

    private fun ComposeUiTest.barTop() = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot.top

    /** How far the list grows the bar: opens it with a tap to measure, then closes it again. */
    private fun ComposeUiTest.measureRange(f: Fixture): Float {
        val closed = barTop()
        open(f)
        val range = closed - barTop()
        tapCover()
        awaitClosed(f)
        return range
    }

    /** Drags the bar [dy] px down (up when negative) in slow steps, so nothing reads as a fling; the finger stays. */
    private fun ComposeUiTest.hold(dy: Float, start: Boolean = true) {
        onNodeWithTag(BAR_TAG).performTouchInput {
            if (start) down(center)
            repeat(DRAG_STEPS) { moveBy(Offset(0f, dy / DRAG_STEPS), delayMillis = SLOW_MS) }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.release() {
        onNodeWithTag(BAR_TAG).performTouchInput { up() }
        waitForIdle()
    }

    private fun ComposeUiTest.escape(input: Back) {
        runOnUiThread { input.press() }
        waitForIdle()
    }

    /** Back, as Android's back button and the desktop window's Escape key (Compose's own input there) send it. */
    private class Back : NavigationEventInput() {
        fun press() = dispatchOnBackCompleted()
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
    fun `the bar shows what plays and where, its device line under the title`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide)
                // The title with the episode beside it, the TV under it, one play/pause and no Connect button.
                val title = onNodeWithText("Arrival", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val episode = onNodeWithText("S1 E2 · Pilot", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val device = onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue(episode.left >= title.right, "the episode follows the title: $title, $episode")
                assertTrue(abs(episode.bottom - title.bottom) < 4f, "on the same line: $title, $episode")
                assertEquals(title.left, device.left, 0.5f, "the device line starts where the title does")
                assertTrue(device.top >= title.bottom, "under it: $title, $device")
                onNodeWithText("Living room", useUnmergedTree = true).assertExists()
                onNodeWithContentDescription("Quay Connect").assertDoesNotExist()
                onNodeWithTag(CHIP_TAG).assertDoesNotExist()
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `a tap on the bar opens it into the devices, and a tap on its header closes it`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide)
                val closed = onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
                assertTrue(!exists(DEVICES_TAG))
                open(f)
                // Every device that can play, with what it does; the bar's row is the header, moved up on top.
                onNodeWithText("Arrival · S1 E2 · Pilot", useUnmergedTree = true).assertExists()
                onNodeWithText("This device", useUnmergedTree = true).assertExists()
                val header = onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
                val list = onNodeWithTag(DEVICES_TAG).getUnclippedBoundsInRoot()
                assertTrue(header.top < closed.top - 60.dp, "the header rose: $closed -> $header")
                assertEquals(closed.width, header.width, "as wide as the bar")
                assertEquals(header.left, list.left, "the list is the same container")
                assertTrue(list.top >= header.bottom, "the list is below the header: $header, $list")

                tapCover()
                awaitClosed(f)
                assertEquals(closed.top, onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot().top)
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `play and pause only play and pause, open or closed`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        onNodeWithContentDescription("Pause").performClick()
        waitUntil(timeoutMillis = 3_000) { f.sent(SendConnectCommandInputBody.Action.PAUSE).isNotEmpty() }
        assertEquals("tv", f.server.sent.last().first)
        onNodeWithContentDescription("Play").assertExists()
        waitForIdle()
        assertTrue(!f.host.expanded, "the tap on play/pause left the bar closed")

        open(f)
        onNodeWithContentDescription("Play").performClick()
        waitUntil(timeoutMillis = 3_000) { f.sent(SendConnectCommandInputBody.Action.RESUME).isNotEmpty() }
        waitForIdle()
        assertTrue(f.host.expanded, "the tap on play/pause left the bar open")
        f.scope.cancel()
    }

    @Test
    fun `the cover shows that a tap closes the bar only while it is open`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        assertTrue(!exists(HINT_TAG))
        open(f)
        val hint = onNodeWithTag(HINT_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val bar = onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
        assertTrue(hint.left < bar.left + 40.dp && hint.top >= bar.top, "over the cover: $hint in $bar")
        tapCover()
        awaitClosed(f)
        assertTrue(!exists(HINT_TAG), "the hint left with the list")
        f.scope.cancel()
    }

    @Test
    fun `picking a device in the open bar moves playback there and closes it`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide)
                open(f)
                onNodeWithText("Pixel").performClick()
                waitUntil(timeoutMillis = 3_000) { f.server.activated == listOf("phone") }
                awaitClosed(f)
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `back, a tap beside it and a downward drag close the open bar, an upward drag opens it`() =
        runDesktopComposeUiTest(420, 860) {
            val back = Back()
            val f = overlay(wide = false, back = back)
            open(f)
            back.press()
            awaitClosed(f)

            open(f)
            onRoot().performTouchInput { click(Offset(210f, 120f)) }
            awaitClosed(f)

            // Quick flicks, the finger staying on the container: the way they go decides.
            onNodeWithTag(BAR_TAG).performTouchInput {
                swipeUp(startY = centerY, endY = centerY - 60f, durationMillis = 60)
            }
            waitUntil(timeoutMillis = 3_000) { f.host.expanded && exists(DEVICES_TAG) }
            waitForIdle()
            onNodeWithTag(BAR_TAG).performTouchInput {
                swipeDown(startY = centerY, endY = centerY + 60f, durationMillis = 60)
            }
            awaitClosed(f)
            f.scope.cancel()
        }

    @Test
    fun `the bar follows a drag up or down and settles open or closed by where it was let go`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            val closed = barTop()
            val range = measureRange(f)
            val opened = closed - range
            assertTrue(range > 60f, "the list grows the bar: $range")

            hold(-range * 0.3f)
            assertEquals(closed - range * 0.3f, barTop(), 1.5f, "the header rose with the finger")
            assertTrue(!f.host.expanded)
            release()
            assertEquals(closed, barTop(), 0.5f, "let go short of halfway, it fell back closed")
            assertTrue(!f.host.expanded)

            hold(-range * 0.7f)
            assertEquals(closed - range * 0.7f, barTop(), 1.5f)
            release()
            assertTrue(f.host.expanded, "past halfway it opened")
            assertEquals(opened, barTop(), 0.5f)

            hold(range * 0.3f)
            assertEquals(opened + range * 0.3f, barTop(), 1.5f, "the header came down with the finger")
            release()
            assertTrue(f.host.expanded)
            assertEquals(opened, barTop(), 0.5f)

            hold(range * 0.7f)
            release()
            awaitClosed(f)
            assertEquals(closed, barTop(), 0.5f)
            f.scope.cancel()
        }

    @Test
    fun `a drag that leaves the container gives up and springs back to how the bar was`() {
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            val closed = barTop()
            val range = measureRange(f)
            // Up past the top of the opened container still opens it: the finger kept going the way it pulled.
            hold(-(range + 80f))
            assertTrue(f.host.drag.dragging, "running on past the open top is still the drag")
            release()
            assertTrue(f.host.expanded)
            hold(range + 80f)
            release()
            awaitClosed(f)
            assertEquals(closed, barTop(), 0.5f)
            // Up a little, then off the side.
            hold(-range * 0.6f)
            onNodeWithTag(BAR_TAG).performTouchInput { moveBy(Offset(-(width / 2 + 6f), 0f), delayMillis = SLOW_MS) }
            waitForIdle()
            assertTrue(!f.host.drag.dragging, "given up")
            assertEquals(closed, barTop(), 0.5f, "back to closed with the finger still down")
            hold(-40f, start = false)
            assertEquals(closed, barTop(), 0.5f, "the finger moves nothing more")
            release()
            assertTrue(!f.host.expanded)
            assertEquals(closed, barTop(), 0.5f)
            f.scope.cancel()
        }
        runDesktopComposeUiTest(1100, 800) {
            val f = overlay(wide = true)
            open(f)
            val opened = barTop()
            // Down a little, then off the side.
            hold(30f)
            assertTrue(barTop() > opened + 20f)
            onNodeWithTag(BAR_TAG).performTouchInput { moveBy(Offset(-300f, 0f), delayMillis = SLOW_MS) }
            waitForIdle()
            assertTrue(f.host.expanded)
            assertEquals(opened, barTop(), 0.5f, "back open with the finger still down")
            release()
            assertTrue(f.host.expanded)
            assertEquals(opened, barTop(), 0.5f)
            f.scope.cancel()
        }
    }

    @Test
    fun `Escape during a drag gives it up, and otherwise closes the open bar`() = runDesktopComposeUiTest(420, 860) {
        // The desktop window turns Escape into a completed back, which is what this sends.
        val keys = Back()
        val f = overlay(wide = false, back = keys)
        val closed = barTop()
        hold(-60f)
        assertTrue(barTop() < closed - 50f)
        escape(keys)
        assertTrue(!f.host.expanded)
        assertEquals(closed, barTop(), 0.5f, "back to closed with the finger still down")
        hold(-60f, start = false)
        assertEquals(closed, barTop(), 0.5f, "the finger moves nothing more")
        release()
        assertTrue(!f.host.expanded)

        open(f)
        val opened = barTop()
        hold(40f)
        escape(keys)
        assertTrue(f.host.expanded)
        assertEquals(opened, barTop(), 0.5f)
        release()
        assertTrue(f.host.expanded)
        assertEquals(opened, barTop(), 0.5f)

        escape(keys)
        awaitClosed(f)
        f.scope.cancel()
    }

    @Test
    fun `the container keeps the bar's corners as it opens`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        runOnIdle { f.host.expand() }
        waitUntil(timeoutMillis = 3_000) { exists(DEVICES_TAG) }
        waitForIdle()
        val header = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot
        val image = onRoot().captureToImage().toPixelMap()
        // 7 px in from the top-left on both axes lies inside the bar's 20 dp corner but outside a 28 dp one: the
        // played part of the fill shows there just as it does at the header's middle.
        val x = (header.left + 7).toInt()
        assertEquals(image[x, header.center.y.toInt()], image[x, (header.top + 7).toInt()], "rounded like the bar")
        f.scope.cancel()
    }

    @Test
    fun `picking another device keeps the bar, on that device with what plays, until it reports`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false, extra = 1)
            open(f)
            onNodeWithText("Device 0").performClick()
            waitUntil(timeoutMillis = 3_000) { f.server.activated == listOf("d0") }
            awaitClosed(f)
            // The server moved playback: Device 0 is active and its player is starting; the TV stopped.
            f.server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("d0", "Device 0", ConnectDevice.Kind.WEB).copy(active = true),
                        device("tv", "Living room", ConnectDevice.Kind.TV),
                        device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                    ),
                ),
            )
            waitUntil(timeoutMillis = 3_000) { f.host.connect.devices.value.first().id == "d0" }
            waitForIdle()
            onNodeWithTag(BAR_TAG).assertExists()
            onNodeWithText("Arrival", useUnmergedTree = true).assertExists()
            onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText("Device 0"))
            f.scope.cancel()
        }

    @Test
    fun `with more devices than fit, the open list scrolls inside 60 percent of the window`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false, extra = 14)
            open(f)
            val header = onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
            val list = onNodeWithTag(DEVICES_TAG).getUnclippedBoundsInRoot()
            assertTrue(list.bottom - header.top <= 860.dp * 0.6f + 1.dp, "capped: $header, $list")
            onNodeWithTag(
                DEVICES_TAG,
            ).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            f.scope.cancel()
        }

    @Test
    fun `the open bar closes when playback elsewhere ends`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        open(f)
        f.server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ),
            ),
        )
        waitUntil(timeoutMillis = 3_000) { !f.host.expanded }
        waitForIdle()
        onNodeWithTag(BAR_TAG).assertDoesNotExist()
        f.scope.cancel()
    }

    @Test
    fun `a bar drag whose handler goes away mid-gesture still ends, once`() = runDesktopComposeUiTest(400, 400) {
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
    fun `the wide window's device menu closes when the bar takes over`() = runDesktopComposeUiTest(1100, 800) {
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
        onNodeWithTag(BAR_TAG).assertExists()
        assertTrue(!f.host.expanded)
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
                assertTrue(!f.host.expanded, "a sideways drag leaves the bar closed")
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
}

private const val DRAG_STEPS = 4

/** Between the moves of a slow drag: long enough apart that letting go reads as no fling. */
private const val SLOW_MS = 200L

/** [content] with its own back dispatcher, fed by [input] when there is one. */
@Composable
private fun WithBackInput(input: NavigationEventInput?, content: @Composable () -> Unit) {
    if (input == null) return content()
    val owner = rememberNavigationEventDispatcherOwner(parent = null)
    DisposableEffect(owner) {
        owner.navigationEventDispatcher.addInput(input)
        onDispose { owner.navigationEventDispatcher.removeInput(input) }
    }
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner, content = content)
}
