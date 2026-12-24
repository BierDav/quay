package quay.ui.shared.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where the remote's ring is drawn, measured in the picture: 4 dp from its item, at a density of 1. */
@OptIn(ExperimentalTestApi::class)
class TvRingTest {
    @Test
    fun `in a scrolling page the ring keeps its gap on all four sides of every item`() = ringTest(
        content = {
            val state = rememberLazyListState()
            LazyColumn(
                Modifier.fillMaxSize().tvSnapScroll(state, Orientation.Vertical),
                state = state,
                contentPadding = PaddingValues(vertical = TvFocusRoom),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                items(12) { Item("Item $it") }
            }
        },
    ) {
        for (index in 1..11) assertRingAround("Item $index", after = Key.DirectionDown)
        for (index in 10 downTo 0) assertRingAround("Item $index", after = Key.DirectionUp)
    }

    @Test
    fun `in a row that scrolls sideways, too`() = ringTest(
        content = {
            val state = rememberLazyListState()
            LazyRow(
                Modifier.fillMaxSize().tvSnapScroll(state, Orientation.Horizontal),
                state = state,
                contentPadding = PaddingValues(horizontal = TvFocusRoom),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(12) { Item("Item $it") }
            }
        },
    ) {
        for (index in 1..11) assertRingAround("Item $index", after = Key.DirectionRight)
        for (index in 10 downTo 0) assertRingAround("Item $index", after = Key.DirectionLeft)
    }

    @Test
    fun `the ring goes around a part of the item, and follows its corners`() = ringTest(
        content = {
            val frame = remember { TvRingFrame() }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(200.dp, 160.dp).semantics { contentDescription = "Card" }.tvRingAround(frame)
                        .focusable(),
                ) {
                    Box(Modifier.size(200.dp, 100.dp).testTag(PART).tvRingFrame(frame, CORNER.dp).background(Grey))
                }
            }
        },
    ) {
        val part = onNodeWithTag(PART).fetchSemanticsNode().boundsInRoot
        waitUntil("the ring is around the part", TIMEOUT_MS) { gaps(part) == List(4) { GAP } }
        // From the centre of a corner outwards, the ring starts as far from the part as beside it.
        val pixels = onRoot().captureToImage().toPixelMap()
        val step = 1 / sqrt(2f)
        val start = (0..100).first { distance ->
            val out = distance * step
            pixels.bright(part.left + CORNER - out, part.top + CORNER - out)
        }
        assertTrue(abs(start - (CORNER + GAP)) <= 1, "the ring starts $start px from the corner's centre")
    }

    @Test
    fun `an item as wide as the screen has its ring inside the screen`() = ringTest(
        content = {
            Box(
                Modifier.fillMaxSize().padding(vertical = 60.dp).semantics { contentDescription = "Wide" }.focusable(),
            )
        },
    ) {
        waitUntil("the ring is inside the screen", TIMEOUT_MS) {
            val pixels = onRoot().captureToImage().toPixelMap()
            val middle = HEIGHT / 2f
            pixels.bright(3f, middle) && pixels.bright(WIDTH - 4f, middle)
        }
    }

    /** Presses [after], which moves focus to [item], and expects the ring at the same distance on all four sides. */
    private fun ComposeUiTest.assertRingAround(item: String, after: Key) {
        onRoot().performKeyInput { pressKey(after) }
        waitForIdle()
        assertEquals(item, focusedDescription())
        val bounds = onAllNodes(isFocused()).fetchSemanticsNodes().single().boundsInRoot
        runCatching { waitUntil(timeoutMillis = TIMEOUT_MS) { gaps(bounds) == List(4) { GAP } } }
        assertEquals(List(4) { GAP }, gaps(bounds), "$item at $bounds: gaps left, above, right and below")
    }

    /** How far the ring's line starts from [item] on the left, above, on the right and below; null where none is. */
    private fun ComposeUiTest.gaps(item: Rect): List<Int?> {
        val pixels = onRoot().captureToImage().toPixelMap()
        val middle = item.center
        return listOf<(Int) -> Boolean>(
            { pixels.bright(item.left - 1 - it, middle.y) },
            { pixels.bright(middle.x, item.top - 1 - it) },
            { pixels.bright(item.right + it, middle.y) },
            { pixels.bright(middle.x, item.bottom + it) },
        ).map { bright -> (0..SEARCH).firstOrNull(bright) }
    }

    private fun PixelMap.bright(x: Float, y: Float): Boolean =
        x.toInt() in 0 until width && y.toInt() in 0 until height &&
            this[x.toInt(), y.toInt()].luminance() > 0.8f

    private fun ComposeUiTest.focusedDescription(): String = onAllNodes(isFocused()).fetchSemanticsNodes()
        .firstOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()

    @Composable
    private fun Item(name: String) = Box(
        Modifier.size(160.dp, 48.dp).background(Grey).semantics { contentDescription = name }.focusable(),
    )

    private fun ringTest(content: @Composable () -> Unit, check: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            setContent {
                TvRemoteScope(TvRemote(), onExit = {}) {
                    Box(Modifier.fillMaxSize().background(Color.Black)) { content() }
                }
            }
            waitUntil("something has focus", TIMEOUT_MS) { focusedDescription().isNotEmpty() }
            check()
        }

    private companion object {
        const val WIDTH = 480
        const val HEIGHT = 270
        const val PART = "part"
        const val GAP = 4
        const val CORNER = 20
        const val SEARCH = 12
        const val TIMEOUT_MS = 5_000L
        val Grey = Color(0xFF404040)
    }
}
