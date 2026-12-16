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
import androidx.compose.ui.test.onLast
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

/** The bar while nothing plays, the device it remembers, and drags past open or closed. */
@OptIn(ExperimentalTestApi::class)
internal class ConnectIdleBarTest : ConnectOverlayHarness() {
    @Test
    fun `when playback elsewhere ends the open bar stays, as the device select`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, remembered = "tv")
        open(f)
        f.server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ),
            ),
        )
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithText(WATCH_ON, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        assertTrue(f.host.expanded, "still open")
        onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText("Living room"))
        onNodeWithContentDescription("Pause").assertDoesNotExist()
        f.scope.cancel()
    }

    @Test
    fun `with nothing playing the bar shows the device to watch on, in the safe area above the bottom bar`() {
        for (wide in listOf(false, true)) {
            for (remembered in listOf(null, "tv")) {
                runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                    val insets = WindowInsets(bottom = 48.dp)
                    val f = overlay(wide, playback = null, remembered = remembered, shellInsets = insets)
                    onNodeWithText(WATCH_ON, useUnmergedTree = true).assertExists()
                    val name = if (remembered == null) "This device" else "Living room"
                    onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText(name))
                    onNodeWithContentDescription("Play").assertDoesNotExist()
                    val bar = onNodeWithTag(BAR_TAG).getUnclippedBoundsInRoot()
                    if (!wide) assertTrue(bar.bottom <= 860.dp - 48.dp - 80.dp, "above the bottom bar: $bar")
                    f.scope.cancel()
                }
            }
        }
    }

    @Test
    fun `picking a device while nothing plays selects it and sends nothing`() {
        for (wide in listOf(false, true)) {
            runDesktopComposeUiTest(if (wide) 1100 else 420, if (wide) 800 else 860) {
                val f = overlay(wide, playback = null)
                open(f)
                onNodeWithText("Ready to play", useUnmergedTree = true).assertExists()
                onAllNodesWithText("Living room").onLast().performClick()
                awaitClosed(f)
                assertEquals("tv", f.host.connect.remembered.value)
                assertTrue(f.server.activated.isEmpty() && f.server.sent.isEmpty(), "sent ${f.server.sent}")
                onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText("Living room"))
                f.scope.cancel()
            }
        }
    }

    @Test
    fun `the bar stands in with this device while the remembered one is offline, and returns to it`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false, playback = null, remembered = "tv")
            onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText("Living room"))
            f.server.events.trySend(ConnectEvent.Devices(listOf(device("phone", "Pixel", ConnectDevice.Kind.PHONE))))
            waitUntil(timeoutMillis = 3_000) { f.host.connect.devices.value.size == 1 }
            waitForIdle()
            onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText("This device"))
            f.server.events.trySend(
                ConnectEvent.Devices(
                    listOf(
                        device("tv", "Living room", ConnectDevice.Kind.TV),
                        device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                    ),
                ),
            )
            waitUntil(timeoutMillis = 3_000) { f.host.connect.devices.value.size == 2 }
            waitForIdle()
            onNodeWithTag(DEVICE_LINE_TAG, useUnmergedTree = true).assert(hasText("Living room"))
            f.scope.cancel()
        }

    @Test
    fun `the bar hides while this device is offline`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, playback = null)
        onNodeWithTag(BAR_TAG).assertExists()
        f.host.connect.stop()
        waitUntil(timeoutMillis = 3_000) { !exists(BAR_TAG) }
        f.scope.cancel()
    }

    @Test
    fun `a drag past open or closed gives way less and less, and springs back`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        val closed = barTop()
        val range = measureRange(f)
        // Down from closed: the bar squashes a little onto its bottom edge, however far the finger goes.
        hold(120f)
        val squashed = barTop() - closed
        hold(400f, start = false)
        val further = barTop() - closed
        assertTrue(squashed > 1f, "it gave way: $squashed")
        assertTrue(further > squashed && further < squashed * 2, "less and less: $squashed, then $further")
        assertTrue(further <= 64f * 0.12f + 0.5f, "bounded: $further")
        release()
        assertEquals(closed, barTop(), 0.5f, "springs back")
        assertTrue(!f.host.expanded)

        open(f)
        val opened = closed - range
        hold(-500f)
        val stretched = opened - barTop()
        assertTrue(stretched > 2f && stretched <= 24f, "stretched a little past open: $stretched")
        release()
        assertTrue(f.host.expanded)
        assertEquals(opened, barTop(), 0.5f, "springs back")
        f.scope.cancel()
    }

    @Test
    fun `a drag down on the list from its top closes the bar`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false, extra = 14)
        open(f)
        val opened = barTop()
        // Up first: the list scrolls rather than the bar moving.
        onNodeWithTag(DEVICES_TAG).performTouchInput {
            down(center)
            repeat(DRAG_STEPS) { moveBy(Offset(0f, -30f), delayMillis = SLOW_MS) }
            up()
        }
        waitForIdle()
        assertEquals(opened, barTop(), 0.5f, "the list scrolled")
        // Down: the list scrolls back to its top, then the bar follows the finger.
        onNodeWithTag(DEVICES_TAG).performTouchInput {
            down(center)
            repeat(DRAG_STEPS * 2) { moveBy(Offset(0f, 60f), delayMillis = SLOW_MS) }
        }
        waitForIdle()
        assertTrue(barTop() > opened + 200f, "the bar came down with the finger: $opened -> ${barTop()}")
        onNodeWithTag(DEVICES_TAG).performTouchInput { up() }
        awaitClosed(f)
        f.scope.cancel()
    }

    @Test
    fun `a drag up on a list that fits stretches the open bar a little, then it springs back`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            open(f)
            val top = barTop()
            onNodeWithTag(DEVICES_TAG).performTouchInput {
                down(center)
                repeat(DRAG_STEPS) { moveBy(Offset(0f, -100f), delayMillis = SLOW_MS) }
            }
            waitForIdle()
            val stretched = top - barTop()
            assertTrue(stretched > 2f && stretched <= 24f, "stretched: $stretched")
            onNodeWithTag(DEVICES_TAG).performTouchInput { up() }
            waitForIdle()
            assertTrue(f.host.expanded)
            assertEquals(top, barTop(), 0.5f)
            f.scope.cancel()
        }
}
