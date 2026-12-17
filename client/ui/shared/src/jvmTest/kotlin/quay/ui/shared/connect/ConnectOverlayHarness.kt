package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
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
import quay.api.generated.models.ConnectCastReceiver
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.ConnectPairing
import quay.api.generated.models.ConnectPlayback
import quay.api.generated.models.SendConnectCommandInputBody
import quay.ui.shared.QuayRail
import quay.ui.shared.ShellConnectOverlay
import quay.ui.theme.QuayTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The Connect overlay over a stand-in server, and the gestures the overlay tests drive it with.
 *
 * The Connect tests use Compose's v2 test runner: the old one runs composition work at once on whichever thread asks,
 * and Nucleus's Dispatchers.Main sends snapshot notifications from its own thread, so on a busy machine layout ran
 * there and Compose failed with "Detected multithreaded access to SnapshotStateObserver".
 */
@OptIn(ExperimentalTestApi::class)
internal open class ConnectOverlayHarness {
    protected val t0 = Instant.parse("2026-12-15T20:00:00Z")

    protected fun device(id: String, name: String, kind: ConnectDevice.Kind, playback: ConnectPlayback? = null) =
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

    protected val arrival = ConnectPlayback(
        durationSeconds = 6960.0,
        paused = false,
        positionSeconds = 600.0,
        title = "Arrival",
        subtitle = "S1 E2 · Pilot",
        titleId = "0195a000-0000-7000-8000-000000000001",
        videoId = "0195a000-0000-7000-8000-000000000002",
    )

    protected class Fixture(val host: ConnectHost, val server: FakeConnectServer, val scope: CoroutineScope) {
        /** How often the player's Connect card ([panel]) closed after a pick. */
        val closes = AtomicInteger()
    }

    /**
     * The overlay on a phone ([wide] false) or a wide window, the TV playing [playback] unless it is null, with
     * [cast] for what else the bar lists to cast to. The TV reaches [tvReceivers], casting to [tvCasting] and waiting
     * for the code of [tvPairing]. With
     * [panel], the player's Connect card is there too, at the top left, over the same Connect.
     */
    protected fun ComposeUiTest.overlay(
        wide: Boolean,
        playback: ConnectPlayback? = arrival,
        extra: Int = 0,
        width: Int = if (wide) 1100 else 420,
        height: Int = if (wide) 800 else 860,
        shellInsets: WindowInsets? = null,
        back: NavigationEventInput? = null,
        remembered: String? = null,
        cast: ConnectCastTargets? = null,
        tvReceivers: List<ConnectCastReceiver>? = null,
        tvCasting: String? = null,
        tvPairing: ConnectPairing? = null,
        panel: Boolean = false,
    ): Fixture {
        val server = FakeConnectServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val connect = QuayConnect(
            ConnectIdentity("phone", "Pixel", ConnectDevice.Kind.PHONE),
            server,
            scope,
            store = InMemoryConnectDeviceStore(remembered),
        )
        val host = ConnectHost(connect)
        connect.start()
        server.events.trySend(ConnectEvent.Online)
        val others = List(extra) { device("d$it", "Device $it", ConnectDevice.Kind.WEB) }
        server.events.trySend(
            ConnectEvent.Devices(
                listOf(
                    device("tv", "Living room", ConnectDevice.Kind.TV, playback)
                        .copy(receivers = tvReceivers, casting = tvCasting, pairing = tvPairing),
                    device("phone", "Pixel", ConnectDevice.Kind.PHONE),
                ) + others,
            ),
        )
        val fixture = Fixture(host, server, scope)
        setContent {
            WithBackInput(back) {
                QuayTheme {
                    Box(
                        Modifier.size(width.dp, height.dp).background(MaterialTheme.colorScheme.background)
                            .connectTouchpad(host),
                    ) {
                        if (shellInsets != null) {
                            ShellConnectOverlay(host, store = null, wide = wide, insets = shellInsets, cast = cast)
                        } else {
                            ConnectOverlay(host, store = null, wide = wide, barBottom = 80.dp, cast = cast)
                        }
                        if (panel) {
                            Box(Modifier.width(PANEL_WIDTH.dp).background(PANEL_GLASS).testTag(PANEL_TAG)) {
                                ConnectPlayerList(connect, cast, close = {
                                    fixture.closes.incrementAndGet()
                                }, PANEL_INK)
                            }
                        }
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 3_000) { connect.devices.value.size == 2 + extra }
        waitForIdle()
        return fixture
    }

    protected fun Fixture.sent(action: SendConnectCommandInputBody.Action) = server.sent.filter {
        it.second.action ==
            action
    }

    /** Taps the bar on its cover, which opens or closes it. */
    protected fun ComposeUiTest.tapCover() = onNodeWithTag(BAR_TAG).performTouchInput { click(Offset(30f, centerY)) }

    protected fun ComposeUiTest.exists(tag: String) =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Opens the bar with a tap and waits until it has grown into the list. */
    protected fun ComposeUiTest.open(f: Fixture) {
        tapCover()
        waitUntil(timeoutMillis = 3_000) { f.host.expanded && exists(DEVICES_TAG) }
        waitForIdle()
    }

    protected fun ComposeUiTest.awaitClosed(f: Fixture) {
        waitUntil(timeoutMillis = 3_000) { !f.host.expanded }
        waitForIdle()
        assertTrue(!exists(DEVICES_TAG), "the list folded away")
    }

    protected fun ComposeUiTest.barTop() = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot.top

    /** How far the list grows the bar: opens it with a tap to measure, then closes it again. */
    protected fun ComposeUiTest.measureRange(f: Fixture): Float {
        val closed = barTop()
        open(f)
        val range = closed - barTop()
        tapCover()
        awaitClosed(f)
        return range
    }

    /** Drags the bar [dy] px down (up when negative) in slow steps, so nothing reads as a fling; the finger stays. */
    protected fun ComposeUiTest.hold(dy: Float, start: Boolean = true) {
        onNodeWithTag(BAR_TAG).performTouchInput {
            if (start) down(center)
            repeat(DRAG_STEPS) { moveBy(Offset(0f, dy / DRAG_STEPS), delayMillis = SLOW_MS) }
        }
        waitForIdle()
    }

    protected fun ComposeUiTest.release() {
        onNodeWithTag(BAR_TAG).performTouchInput { up() }
        waitForIdle()
    }

    protected fun ComposeUiTest.escape(input: Back) {
        runOnUiThread { input.press() }
        waitForIdle()
    }

    /** Back, as Android's back button and the desktop window's Escape key (Compose's own input there) send it. */
    protected class Back : NavigationEventInput() {
        fun press() = dispatchOnBackCompleted()
    }
}

internal const val DRAG_STEPS = 4
internal const val PANEL_TAG = "player-connect-panel"
private const val PANEL_WIDTH = 380
private val PANEL_GLASS = Color(0xFF282828)
private val PANEL_INK = Color(0xFFF7F7F7)
internal const val WATCH_ON = "Watch on"

/** Between the moves of a slow drag: long enough apart that letting go reads as no fling. */
internal const val SLOW_MS = 200L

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
