package quay.ui.player

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import quay.ui.shared.tv.TV_SEEK_SETTLE_MS
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import androidx.compose.ui.graphics.Color as ComposeColor

/** Moving along the video with a TV remote's left and right: over nothing but the timeline and its pictures. */
@OptIn(ExperimentalTestApi::class)
class PlayerTvSeekTest {
    private val bed = PlayerTestBed()

    @AfterTest
    fun tearDown() = bed.close()

    @Test
    fun `left and right without the HUD bring up only the timeline, with pictures, and move at once`() = player {
        val fake = bed.show(this, atMs = START_MS, tv = true)
        bed.play(this, fake, HUD_TIMEOUT_MS)
        assertTrue(!shows("Seek"), "the HUD is hidden")

        press(Key.DirectionRight)
        bed.play(this, fake, 400)
        assertEquals("Seek", focusedLabel())
        assertTrue(!shows("Pause") && !shows("Audio and subtitles") && !shows("Back"), "only the timeline shows")
        assertPictureNear(START_MS + STEP_MS)
        bed.capture(this, "tv-seek-pictures")

        press(Key.DirectionRight)
        press(Key.DirectionRight)
        press(Key.DirectionLeft)
        bed.play(this, fake, 400)
        assertPictureNear(START_MS + 2 * STEP_MS)
        assertTrue(fake.shown.seeks.none { it > START_MS + 1_000 }, "the video waits for the remote to rest")

        bed.play(this, fake, TV_SEEK_SETTLE_MS)
        val seek = fake.shown.seeks.last()
        assertTrue(abs(seek - START_MS - 2 * STEP_MS) < 5_000, "then follows, to $seek")
        assertTrue(tagged(THUMBNAIL_TAG).isEmpty(), "and the pictures are gone")

        bed.play(this, fake, HUD_TIMEOUT_MS)
        assertTrue(!shows("Seek"), "the timeline hides again")
    }

    @Test
    fun `up from the timeline brings up the rest of the HUD`() = player {
        val fake = bed.show(this, atMs = START_MS, tv = true)
        bed.play(this, fake, HUD_TIMEOUT_MS)
        press(Key.DirectionLeft)
        bed.play(this, fake, 300)
        press(Key.DirectionUp)
        bed.play(this, fake, 300)
        assertEquals("Pause", focusedLabel())
        assertTrue(shows("Audio and subtitles"))

        press(Key.DirectionDown)
        bed.play(this, fake, 300)
        while (focusedLabel() != "Seek") press(Key.DirectionDown)
        press(Key.DirectionRight)
        bed.play(this, fake, 300)
        assertTrue(shows("Audio and subtitles"), "the HUD stays whole while the seeker moves in it")
        bed.capture(this, "tv-seek-in-hud")
    }

    @Test
    fun `the focused seeker grows and wears no ring`() = player {
        bed.hasThumbnails = false
        val fake = bed.show(this, atMs = START_MS, tv = true)
        bed.play(this, fake, HUD_TIMEOUT_MS)
        press(Key.DirectionRight)
        bed.play(this, fake, TV_SEEK_SETTLE_MS + 600)
        assertEquals("Seek", focusedLabel())
        bed.capture(this, "tv-seeker-focused")
        val seeker = onNodeWithContentDescription("Seek").fetchSemanticsNode().boundsInRoot
        val pixels = onRoot().captureToImage().toPixelMap()
        // The ring would run around the seeker's box, some way above and below its line.
        val x = (seeker.left + seeker.width * .8f).toInt()
        for (y in (seeker.top - 8).toInt()..(seeker.bottom + 8).toInt()) {
            if (y !in 0 until pixels.height || abs(y - seeker.center.y) < 6) continue
            assertTrue(pixels[x, y].luma() < .3f, "no ring at $y, ${y - seeker.center.y} from the line")
        }
        // Resting, the line is 4 dp thick; grown, 6.
        assertTrue(pixels[x, (seeker.center.y - 2.5f).toInt()].luma() > .2f, "the line has grown")
    }

    /** The picture in the middle of the screen is the one the server has for [ms]. */
    private fun DesktopComposeUiTest.assertPictureNear(ms: Long) {
        val center = tagged(THUMBNAIL_TAG).map { it.boundsInRoot }.maxBy { it.width }
        assertEquals(WIDTH / 2f, center.center.x, 2f)
        val pixel = onRoot().captureToImage().toPixelMap()[center.center.x.toInt(), center.center.y.toInt()]
        val near = listOf(ms - 5_000, ms, ms + 5_000).map { ComposeColor(colorAt(it)) }
        assertTrue(near.any { it.isNear(pixel) }, "$pixel is none of $near")
    }

    private fun ComposeColor.isNear(other: ComposeColor) =
        abs(red - other.red) + abs(green - other.green) + abs(blue - other.blue) < .03f

    private fun ComposeColor.luma() = .3f * red + .6f * green + .1f * blue

    private fun player(test: suspend DesktopComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(WIDTH, 540, testTimeout = 6.minutes, block = test)

    private companion object {
        const val WIDTH = 960
        const val START_MS = 12 * 60_000L
        const val HUD_TIMEOUT_MS = 3_500L

        /** A hundredth of the episode. */
        const val STEP_MS = PlayerTestBed.DURATION_MS / 100
    }
}
