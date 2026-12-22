package quay.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.snapping.SnapPosition
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTrackpadInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopOverscrollTest {
    @Test
    fun `trackpad pulling from a resting edge stretches and then settles`() = runDesktopComposeUiTest(240, 240) {
        lateinit var endPan: () -> Unit
        setContent {
            DesktopOverscroll { stretch, trackpad ->
                endPan = trackpad::endPan
                Box(Modifier.fillMaxSize().background(Color.Black).then(stretch)) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        Spacer(Modifier.height(100.dp))
                        Box(Modifier.fillMaxWidth().height(10.dp).background(Color.Red))
                        Spacer(Modifier.height(500.dp))
                    }
                }
            }
        }
        fun marker() = onRoot().captureToImage().toPixelMap()[120, 101]
        assertEquals(Color.Red, marker())
        onRoot().performTrackpadInput {
            moveTo(center)
            panStart()
            panMoveBy(Offset(0f, -160f))
        }
        assertEquals(Color.Black, marker())
        onRoot().performTrackpadInput { panEnd() }
        waitForIdle()
        assertEquals(Color.Red, marker())

        onRoot().performTrackpadInput {
            panStart()
            panMoveBy(Offset(0f, -160f))
        }
        assertEquals(Color.Black, marker())
        // Native back captures the stream here, so no PanEnd reaches Compose.
        runOnIdle { endPan() }
        waitForIdle()
        assertEquals(Color.Red, marker())
    }

    @Test
    fun `a pan that reaches the end of a row midway stretches it`() = runDesktopComposeUiTest(400, 100) {
        val row = setRow()
        mainClock.autoAdvance = false
        onRoot().performTrackpadInput {
            moveTo(center)
            panStart()
        }
        // The tenth step lands exactly on the end; Compose keeps every later one to itself.
        repeat(10) { step(20f) }
        assertEquals(ROW_END, row.position())
        assertEquals(LAST_CARD, lastCard(), "nothing pulls on the row yet")
        repeat(4) { step(20f) }
        assertTrue(lastCard() < LAST_CARD, "the row stretches under the fingers")

        repeat(4) { step(-20f) }
        assertEquals(ROW_END, row.position(), "moving back takes the stretch away first")
        assertEquals(LAST_CARD, lastCard())
        step(-20f)
        assertEquals(ROW_END - 20, row.position(), "and then scrolls")
        onRoot().performTrackpadInput { panEnd() }
    }

    @Test
    fun `a fling into the end of a row stretches it and springs back`() = runDesktopComposeUiTest(400, 100) {
        val row = setRow()
        mainClock.autoAdvance = false
        onRoot().performTrackpadInput {
            moveTo(center)
            panStart()
            repeat(5) { panMoveBy(Offset(30f, 0f)) }
            panEnd()
        }
        assertTrue(row.position() < ROW_END, "the fingers lift short of the end")
        val shown = List(60) {
            mainClock.advanceTimeBy(16)
            if (row.position() == ROW_END) lastCard() else LAST_CARD
        }
        assertEquals(ROW_END, row.position())
        assertTrue(shown.min() < LAST_CARD, "the end takes up the fling")
        assertEquals(LAST_CARD, shown.last(), "and lets go of it")
    }

    @Test
    fun `fingers coming down hold a flinging row until they lift`() = runDesktopComposeUiTest(400, 100) {
        val row = setRow(cards = 60, snaps = true)
        mainClock.autoAdvance = false
        onRoot().performTrackpadInput {
            moveTo(center)
            panStart()
            repeat(5) { panMoveBy(Offset(30f, 0f)) }
            panEnd()
        }
        mainClock.advanceTimeBy(100)
        val flung = row.position()
        mainClock.advanceTimeBy(48)
        assertTrue(row.position() > flung, "the row flings")

        runOnIdle { trackpad.touch() }
        mainClock.advanceTimeBy(16)
        val held = row.position()
        assertTrue(held % 100 != 0, "the row was caught between two cards")
        mainClock.advanceTimeBy(1_000)
        assertEquals(held, row.position(), "the row holds still under the fingers")

        runOnIdle { trackpad.lift() }
        mainClock.advanceTimeBy(48)
        val settling = row.position()
        assertTrue(settling != held, "it settles once they lift")
        runOnIdle { trackpad.touch() }
        mainClock.advanceTimeBy(500)
        assertTrue(row.firstVisibleItemScrollOffset != 0, "and stops again under another touch")
        // A tap: down and up again before the row gets to run.
        runOnIdle { trackpad.lift() }
        mainClock.advanceTimeBy(48)
        runOnIdle {
            trackpad.touch()
            trackpad.lift()
        }
        mainClock.advanceTimeBy(1_000)
        assertEquals(0, row.firstVisibleItemScrollOffset, "it lines up")
        assertTrue(abs(row.position() - held) <= 50, "with the closest card")

        // Caught again, but this time the fingers drag the row on before they lift.
        onRoot().performTrackpadInput {
            panStart()
            repeat(5) { panMoveBy(Offset(30f, 0f)) }
            panEnd()
        }
        mainClock.advanceTimeBy(100)
        runOnIdle { trackpad.touch() }
        mainClock.advanceTimeBy(500)
        val caught = row.position()
        onRoot().performTrackpadInput {
            panStart()
            repeat(3) { panMoveBy(Offset(-10f, 0f)) }
        }
        mainClock.advanceTimeBy(64)
        assertEquals(caught - 30, row.position(), "the row follows the fingers")
        onRoot().performTrackpadInput {
            advanceEventTime(500)
            trackpad.lift()
            panEnd()
        }
        mainClock.advanceTimeBy(1_000)
        assertEquals(0, row.firstVisibleItemScrollOffset, "and lines up as they lift")
    }

    /** One pan step and a frame. Compose asks for frames as long as a pan is open, so the row is never idle then. */
    private fun ComposeUiTest.step(distance: Float) {
        onRoot().performTrackpadInput { panMoveBy(Offset(distance, 0f)) }
        mainClock.advanceTimeBy(16)
    }

    /** Where the last card starts on screen, with the row at its end. */
    private fun ComposeUiTest.lastCard(): Int {
        val pixels = onRoot().captureToImage().toPixelMap()
        return (399 downTo 0).first { pixels[it, 50] != pixels[399, 50] } + 1
    }

    private fun LazyListState.position() = firstVisibleItemIndex * 100 + firstVisibleItemScrollOffset

    private lateinit var trackpad: TrackpadBackLink

    /** Cards of 100 px in a row of 400. */
    private fun ComposeUiTest.setRow(cards: Int = 6, snaps: Boolean = false): LazyListState {
        val state = LazyListState()
        setContent {
            DesktopOverscroll { stretch, link ->
                trackpad = link
                Box(Modifier.fillMaxSize().then(stretch)) {
                    val snap = rememberSnapFlingBehavior(state, SnapPosition.Start)
                    LazyRow(state = state, flingBehavior = if (snaps) snap else ScrollableDefaults.flingBehavior()) {
                        items((0 until cards).toList()) {
                            Box(Modifier.size(100.dp).background(if (it % 2 == 0) Color.Red else Color.Blue))
                        }
                    }
                }
            }
        }
        return state
    }

    private companion object {
        const val ROW_END = 200
        const val LAST_CARD = 300
    }
}
