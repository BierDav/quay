package quay.ui.shared.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.ui.theme.QuayTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class HeroWatchButtonsTest {
    @Test
    fun `pressing a hero button widens it while its neighbour yields the room`() = runDesktopComposeUiTest(412, 200) {
        setButtons()
        val watch = bounds(HERO_WATCH_TAG)
        val more = bounds(HERO_MORE_TAG)
        assertEquals(watch.bottom - watch.top, more.bottom - more.top, "both are as tall")

        press(HERO_WATCH_TAG) {
            val grown = bounds(HERO_WATCH_TAG)
            val yielded = bounds(HERO_MORE_TAG)
            assertTrue(grown.width > watch.width + 4.dp, "watch widens: ${watch.width} -> ${grown.width}")
            assertTrue(yielded.width < more.width - 4.dp, "More yields: ${more.width} -> ${yielded.width}")
            assertEquals(grown.left, watch.left, "the group keeps its start")
            assertEquals(yielded.right, more.right, "and its end")
            assertLabelInside("More", yielded)
            capture("hero-buttons-watch-pressed")
        }
        press(HERO_MORE_TAG) {
            val grown = bounds(HERO_MORE_TAG)
            val yielded = bounds(HERO_WATCH_TAG)
            assertTrue(grown.width > more.width + 4.dp, "More widens: ${more.width} -> ${grown.width}")
            assertTrue(yielded.width < watch.width - 4.dp, "watch yields: ${watch.width} -> ${yielded.width}")
            assertLabelInside("Continue watching", yielded)
        }
        assertEquals(watch.width, bounds(HERO_WATCH_TAG).width, "released, the watch button settles back")
    }

    @Test
    fun `the watch button keeps both lines inside on the narrowest phones`() = runDesktopComposeUiTest(320, 200) {
        setButtons()
        press(HERO_MORE_TAG) {
            val watch = bounds(HERO_WATCH_TAG)
            assertLabelInside("Continue watching", watch)
            assertLabelInside("S1 · E2", watch)
            capture("hero-buttons-narrow-more-pressed")
        }
    }

    private fun ComposeUiTest.setButtons() {
        setContent {
            QuayTheme {
                Surface {
                    Box(Modifier.padding(20.dp)) {
                        HeroWatchButtons(
                            label = "Continue watching",
                            subtitle = "S1 · E2",
                            moreLabel = "More",
                            onPlay = {},
                            onMore = {},
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        waitForIdle()
    }

    /** Holds [tag] down until its spring has settled, runs [checks], then lets go and lets it settle again. */
    private fun ComposeUiTest.press(tag: String, checks: () -> Unit) {
        mainClock.autoAdvance = false
        onNodeWithTag(tag).performTouchInput { down(center) }
        mainClock.advanceTimeBy(SETTLE_MS)
        checks()
        onNodeWithTag(tag).performTouchInput { up() }
        mainClock.advanceTimeBy(SETTLE_MS)
        mainClock.autoAdvance = true
        waitForIdle()
    }

    private fun ComposeUiTest.capture(name: String) {
        val dir = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(dir, "$name.png").writeBytes(requireNotNull(png).bytes)
    }

    private fun ComposeUiTest.bounds(tag: String) = onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun ComposeUiTest.assertLabelInside(text: String, button: DpRect) {
        val px = onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val label = with(density) { DpRect(px.left.toDp(), px.top.toDp(), px.right.toDp(), px.bottom.toDp()) }
        assertTrue(
            label.left >= button.left && label.right <= button.right,
            "\"$text\" stays inside its button: $label in $button",
        )
    }

    private companion object {
        const val SETTLE_MS = 1_000L
    }
}
