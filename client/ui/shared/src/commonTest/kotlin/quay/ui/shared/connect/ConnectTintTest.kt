package quay.ui.shared.connect

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import quay.ui.theme.QuayPalette
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

class ConnectTintTest {
    private fun image(vararg parts: Pair<Color, Int>): IntArray =
        parts.flatMap { (color, count) -> List(count) { color.toArgb() } }.toIntArray()

    private fun Color.hue(): Float {
        val hi = max(red, max(green, blue))
        val lo = min(red, min(green, blue))
        val d = hi - lo
        val h = when (hi) {
            red -> ((green - blue) / d).mod(6f)
            green -> (blue - red) / d + 2
            else -> (red - green) / d + 4
        }
        return h * 60f
    }

    @Test
    fun `the theme colour is the image's main hue, not its blacks, whites or greys`() {
        val sunset = image(
            Color.Black to 400,
            Color.White to 200,
            Color(0xFF808080) to 200,
            Color(0xFFE07020) to 150,
            Color(0xFFD06830) to 100,
            Color(0xFF2050C0) to 40,
        )
        val hue = themeColorOf(sunset).hue()
        assertTrue(hue in 15f..35f, "orange expected, got hue $hue")
    }

    @Test
    fun `a black and white image gives a neutral tint`() {
        val seed = themeColorOf(image(Color.Black to 300, Color.White to 300, Color(0xFF777777) to 300))
        assertTrue(abs(seed.red - seed.green) < 0.02f && abs(seed.green - seed.blue) < 0.02f, "grey expected: $seed")
    }

    @Test
    fun `every show's tint keeps Quay's text and icons readable`() {
        val seeds = buildList {
            val saturations = listOf(0.1f, 0.5f, 1f)
            val lightnesses = listOf(0.15f, 0.5f, 0.85f)
            for (hue in 0 until 360 step 15) {
                for (s in saturations) for (l in lightnesses) add(Color.hsl(hue.toFloat(), s, l))
            }
            add(Color.White)
            add(Color.Black)
            add(Color(0xFFFFEB3B))
        }
        for (seed in seeds) {
            val tint = ConnectTint.from(seed)
            for (fill in listOf(tint.container, tint.progress)) {
                assertTrue(contrastOf(QuayPalette.OnSurface, fill) >= TEXT, "title on $fill from $seed")
                assertTrue(contrastOf(QuayPalette.OnSurfaceVariant, fill) >= TEXT, "subtitle on $fill from $seed")
                assertTrue(contrastOf(tint.accent, fill) >= TEXT, "device line on $fill from $seed")
                assertTrue(contrastOf(QuayPalette.Primary, fill) >= ICON, "play/pause on $fill from $seed")
                assertTrue(contrastOf(tint.tile, fill) >= TILE, "a missing cover's tile on $fill from $seed")
            }
            assertTrue(contrastOf(QuayPalette.OnSurfaceVariant, tint.sheet) >= TEXT, "sheet from $seed")
            assertTrue(contrastOf(tint.accent, tint.tile) >= ICON, "a missing cover's icon from $seed")
            assertTrue(
                tint.progress.relativeLuminance() > tint.container.relativeLuminance() * 1.8,
                "progress must stand out from the bar for $seed",
            )
        }
    }

    private companion object {
        const val TEXT = 4.5
        const val ICON = 3.0

        /** What a missing cover's tile needs to stand out from the bar's fills. */
        const val TILE = 1.35
    }
}
