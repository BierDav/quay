package quay.ui.shared.screens

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import quay.ui.shared.connect.contrastOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LogoInkTest {
    private val background = Color(0xFF121316)
    private val ink = Color(0xFFE3E2E6)

    /** A logo of [letters] on a transparent canvas, with [share] of it covered, as TMDB's PNGs are. */
    private fun logo(letters: Color, share: Float = 0.4f, outline: Color? = null): IntArray {
        val size = 1_000
        val covered = (size * share).toInt()
        return IntArray(size) { i ->
            when {
                i < covered -> letters.toArgb()
                outline != null && i < covered + covered / 10 -> outline.toArgb()
                else -> Color.Transparent.toArgb()
            }
        }
    }

    @Test
    fun `a light logo stays as it is`() {
        assertEquals(LogoInk.Original, logoInk(logo(Color.White), background, ink))
        assertEquals(LogoInk.Original, logoInk(logo(Color(0xFFE8B23A)), background, ink))
    }

    @Test
    fun `black lettering is drawn in the page's ink`() {
        assertEquals(LogoInk.Recolor, logoInk(logo(Color.Black), background, ink))
        assertEquals(LogoInk.Recolor, logoInk(logo(Color(0xFF3A3A3A), outline = Color.White), background, ink))
    }

    @Test
    fun `a dark coloured logo is lifted just enough to read and keeps its hue`() {
        val red = Color(0xFF5A0A0A)
        val found = logoInk(logo(red), background, ink)
        assertIs<LogoInk.Lift>(found)
        assertTrue(found.amount in 0.05f..0.95f, "lifted part of the way: ${found.amount}")
        val lifted = lerp(red, ink, found.amount)
        assertTrue(contrastOf(lifted, background) >= 3.0, "reads once lifted: $lifted")
        assertTrue(lifted.red > lifted.green + 0.1f, "still red: $lifted")
    }

    /** A logo sampled as the client samples one, [WIDTH] by [HEIGHT], with [at] the colour at each point. */
    private fun sampled(at: (x: Int, y: Int) -> Color?): IntArray =
        IntArray(WIDTH * HEIGHT) { (at(it % WIDTH, it / WIDTH) ?: Color.Transparent).toArgb() }

    @Test
    fun `a dark coloured word beside lettering that reads is lifted too`() {
        // "Your Christmas or Mine 2" as TMDB has it: "Your Christmas" in red (3.0:1 on the page) is 62% of the logo,
        // "Or Mine 2" in dark green (1.8:1) the rest, a few pixels to its right.
        val red = Color(0xFFC5042F)
        val green = Color(0xFF064A0D)
        val pixels = sampled { x, y ->
            when {
                y !in 10..19 -> null
                x <= 58 -> red
                x >= 63 -> green
                else -> null
            }
        }
        val found = logoInk(pixels, background, ink, WIDTH)
        assertIs<LogoInk.LiftParts>(found)
        val green2 = found.colour(green, ink)
        val red2 = found.colour(red, ink)
        assertTrue(contrastOf(green2, background) >= 3.0, "the green reads once lifted: $green2")
        assertTrue(green2.green > green2.red + 0.1f, "still green: $green2")
        assertEquals(red, red2, "lettering that reads keeps its original colour")
    }

    @Test
    fun `a white wordmark that reads keeps its dark coloured outline as it is`() {
        // White letters in a navy outline one or two pixels thick, which is more than a quarter of the logo: the face
        // reads, and the outline is part of it, not a word of its own.
        val navy = Color(0xFF0A1E5A)
        for ((face, thickness) in listOf(6 to 1, 12 to 2)) {
            val pitch = face + 2 * thickness + 2
            val pixels = sampled { x, y ->
                val inLetter = x % pitch
                val top = 4
                val bottom = top + 2 * face + 2 * thickness - 1
                val inFace = inLetter in thickness until face + thickness && y in top + thickness..bottom - thickness
                when {
                    inLetter >= face + 2 * thickness || y !in top..bottom || x / pitch * pitch + pitch > WIDTH -> null
                    inFace -> Color.White
                    else -> navy
                }
            }
            val outlined = pixels.count { it == navy.toArgb() }.toFloat() / pixels.count { it != 0 }
            assertTrue(outlined >= 0.25f, "a substantial outline: $outlined")
            assertEquals(LogoInk.Original, logoInk(pixels, background, ink, WIDTH), "outline $thickness px")
        }
    }

    @Test
    fun `a small dark accent does not lift a logo that reads`() {
        val pixels = IntArray(1_000) { i ->
            when {
                i < 450 -> Color.White.toArgb()
                i < 500 -> Color(0xFF064A0D).toArgb()
                else -> Color.Transparent.toArgb()
            }
        }
        assertEquals(LogoInk.Original, logoInk(pixels, background, ink))
    }

    @Test
    fun `a transparent image is left alone`() {
        assertEquals(LogoInk.Original, logoInk(IntArray(100), background, ink))
    }

    private companion object {
        const val WIDTH = 96
        const val HEIGHT = 32
    }
}
