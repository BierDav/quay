package quay.ui.shared.connect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import quay.api.generated.models.SendConnectCommandInputBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How the Connect bar feels under a drag past its ends, and under a touchpad. */
@OptIn(ExperimentalTestApi::class)
internal class ConnectDragFeelTest : ConnectOverlayHarness() {
    @Test
    fun `past open or closed the bar gives way less and less without ever stopping`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            val closed = barTop()
            measureRange(f)
            open(f)
            val opened = barTop()

            val up = gives(opened, -PULL)
            assertTrue(up.zipWithNext().all { (a, b) -> b in 0.5f..<a }, "each pull up past open gives less: $up")
            assertTrue(up.sum() > OLD_CAP, "it went past where it used to stop: ${up.sum()}")
            release()
            assertEquals(opened, barTop(), 0.5f, "let go, it went back open")

            tapHeader()
            awaitClosed(f)
            val down = gives(closed, PULL).map { -it }
            assertTrue(
                down.zipWithNext().all { (a, b) ->
                    b in 0.5f..<a
                },
                "each pull down past closed gives less: $down",
            )
            assertTrue(down.sum() > OLD_CAP, "it slid down past where it used to stop: ${down.sum()}")
            release()
            assertEquals(closed, barTop(), 0.5f, "let go, it went back closed")
            f.scope.cancel()
        }

    @Test
    fun `let go past open on a flick farther out, the bar goes straight back`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        measureRange(f)
        open(f)
        val opened = barTop()
        hold(-PULL)
        mainClock.autoAdvance = false
        onNodeWithTag(BAR_TAG).performTouchInput {
            repeat(FLICK_STEPS) { moveBy(Offset(0f, -FLICK / FLICK_STEPS), delayMillis = FRAME_MS) }
            up()
        }
        val letGo = barTop()
        var highest = letGo
        repeat(SETTLE_FRAMES) {
            mainClock.advanceTimeByFrame()
            highest = minOf(highest, barTop())
        }
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals(letGo, highest, 0.5f, "it went on no further than where it was let go")
        assertTrue(f.host.expanded)
        assertEquals(opened, barTop(), 0.5f, "it settled open")
        f.scope.cancel()
    }

    @Test
    fun `a touchpad opens and closes the bar and seeks sideways`() = runDesktopComposeUiTest(420, 860) {
        val f = overlay(wide = false)
        val range = measureRange(f)
        val units = range * 0.7f / (wheelStep.value * density.density)

        // Two fingers up (content scrolls down) open it, as dragging the bar up does.
        swipeTouchpad(units, ScrollWheel.Vertical)
        assertTrue(f.host.expanded, "two fingers up opened the bar")

        swipeTouchpad(-units, ScrollWheel.Vertical)
        awaitClosed(f)

        // Two fingers left (content scrolls right) seek back; right seeks on.
        swipeTouchpad(-units, ScrollWheel.Horizontal)
        assertEquals(1, f.sent(SendConnectCommandInputBody.Action.SEEK).size, "a sideways swipe seeked once")
        assertTrue(!f.host.expanded, "and opened nothing")
        f.scope.cancel()
    }

    @Test
    fun `a touchpad swipe keeps the bar though the bar moves out from under the cursor`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            val range = measureRange(f)
            val closed = barTop()
            expand(f)
            // The cursor rests on the open bar's header while two fingers swipe down frame by frame: the header
            // sinks below the cursor long before the swipe ends, leaving it over the page.
            val cursor = onNodeWithTag(BAR_TAG).fetchSemanticsNode().boundsInRoot.center
            val units = range * 1.5f / (wheelStep.value * density.density) / SWIPE_FRAMES
            mainClock.autoAdvance = false
            repeat(SWIPE_FRAMES) {
                onRoot().performMouseInput {
                    moveTo(cursor)
                    scroll(-units, ScrollWheel.Vertical)
                }
                mainClock.advanceTimeByFrame()
            }
            assertTrue(barTop() > closed, "the whole swipe moved the bar, past closed: ${barTop() - closed}")
            mainClock.autoAdvance = true
            mainClock.advanceTimeBy(IDLE_MS)
            awaitClosed(f)
            assertEquals(closed, barTop(), 0.5f, "it settled closed")
            f.scope.cancel()
        }

    @Test
    fun `a touchpad swipe down on the open list from its top closes the bar, even when the list fits`() =
        runDesktopComposeUiTest(420, 860) {
            val f = overlay(wide = false)
            val range = measureRange(f)
            expand(f)
            val units = range * 0.7f / (wheelStep.value * density.density)
            onNodeWithTag(DEVICES_TAG).performMouseInput {
                moveTo(center)
                repeat(DRAG_STEPS) { scroll(-units / DRAG_STEPS, ScrollWheel.Vertical) }
            }
            mainClock.advanceTimeBy(IDLE_MS)
            awaitClosed(f)
            f.scope.cancel()
        }

    @Test
    fun `a touchpad drag still running when the overlay goes away is given up, not let go`() =
        runDesktopComposeUiTest(400, 400) {
            var shown by mutableStateOf(true)
            var cancelled = 0
            val ended = mutableListOf<Float>()
            val gestures = BarGestures(
                onSeekStart = {},
                onSeek = {},
                onSeekEnd = {},
                onVertical = {},
                onVerticalEnd = { ended += it },
                onVerticalCancel = { cancelled++ },
            )
            setContent {
                if (shown) {
                    val touchpad = rememberTouchpadDrag()
                    Box(Modifier.size(400.dp).testTag("pad").barScrolls(touchpad) { gestures })
                }
            }
            mainClock.autoAdvance = false
            onNodeWithTag("pad").performMouseInput {
                moveTo(center)
                repeat(DRAG_STEPS) { scroll(2f, ScrollWheel.Vertical) }
            }
            shown = false
            mainClock.advanceTimeByFrame()
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(1, cancelled, "given up once")
            assertEquals(emptyList(), ended, "not let go")
        }

    @Test
    fun `a click while a touchpad drags the bar still reaches what it clicks, and ends the drag`() =
        runDesktopComposeUiTest(400, 400) {
            var clicks = 0
            val ended = mutableListOf<Float>()
            val gestures = BarGestures(
                onSeekStart = {},
                onSeek = {},
                onSeekEnd = {},
                onVertical = {},
                onVerticalEnd = { ended += it },
            )
            setContent {
                val touchpad = rememberTouchpadDrag()
                Box(Modifier.size(400.dp).touchpadCapture(touchpad)) {
                    Box(Modifier.size(400.dp).testTag("page").clickable { clicks++ })
                    Box(Modifier.size(100.dp).testTag("pad").barScrolls(touchpad) { gestures })
                }
            }
            mainClock.autoAdvance = false
            onNodeWithTag("pad").performMouseInput {
                moveTo(center)
                repeat(DRAG_STEPS) { scroll(2f, ScrollWheel.Vertical) }
            }
            mainClock.advanceTimeByFrame()
            // Pressed while the drag still runs, let go after it would have ended anyway.
            onNodeWithTag("page").performMouseInput {
                moveTo(Offset(300f, 300f))
                press()
            }
            mainClock.advanceTimeByFrame()
            assertEquals(1, ended.size, "the press ended the drag at once")
            mainClock.advanceTimeBy(IDLE_MS)
            onNodeWithTag("page").performMouseInput { release() }
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(1, clicks, "the click reached the page")
            assertEquals(1, ended.size, "the drag ended, once")
        }

    /** Pulls the bar [STEPS] times by [dy] each, the finger staying down: how far it moved on each pull. */
    private fun ComposeUiTest.gives(from: Float, dy: Float): List<Float> {
        var last = from
        return List(STEPS) { i ->
            hold(dy, start = i == 0)
            val top = barTop()
            (last - top).also { last = top }
        }
    }

    /** A touchpad swipe of [units] in steps, then the stillness that ends it. */
    private fun ComposeUiTest.swipeTouchpad(units: Float, wheel: ScrollWheel) {
        onNodeWithTag(BAR_TAG).performMouseInput {
            moveTo(center)
            repeat(DRAG_STEPS) { scroll(units / DRAG_STEPS, wheel) }
        }
        mainClock.advanceTimeBy(IDLE_MS)
        waitForIdle()
    }
}

private const val STEPS = 3
private const val PULL = 150f
private const val FLICK = 120f
private const val FLICK_STEPS = 3
private const val FRAME_MS = 8L
private const val SETTLE_FRAMES = 60
private const val IDLE_MS = 300L
private const val SWIPE_FRAMES = 12

/** Where the old rubber band stopped (24 dp at density 1). */
private const val OLD_CAP = 24f
