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

    @Test
    fun `a transparent image is left alone`() {
        assertEquals(LogoInk.Original, logoInk(IntArray(100), background, ink))
    }
}
