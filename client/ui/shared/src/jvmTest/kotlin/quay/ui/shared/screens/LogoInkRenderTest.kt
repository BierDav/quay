package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import quay.ui.shared.connect.contrastOf
import quay.ui.theme.QuayTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Title logos as TMDB hands them out, transparent with lettering in the studio's colour, drawn on Quay's dark page: a
 * black logo ("The Other Woman") and a dark red one read once inked, and a white one is drawn as it is. Over bright
 * artwork the shadow follows the inked strokes and leaves the wider gaps open.
 */
@OptIn(ExperimentalTestApi::class)
class LogoInkRenderTest {
    private val out = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "logos").apply { mkdirs() }

    @BeforeTest
    fun useLogos() {
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(LogoFetcher.Factory) }.build(),
        )
    }

    @AfterTest
    fun reset() = SingletonImageLoader.reset()

    @Test
    fun `dark logos are inked to read on the dark page, light ones stay as they are`() =
        runDesktopComposeUiTest(640, 520) {
            var background = Color.Unspecified
            setContent {
                QuayTheme {
                    background = MaterialTheme.colorScheme.background
                    Column(
                        Modifier.fillMaxSize().background(background).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        for (logo in LOGOS.keys) {
                            TitleLogoImage(
                                url = "https://image.tmdb.org/t/p/w500/$logo.png",
                                contentDescription = logo,
                                modifier = Modifier.size(LOGO_WIDTH.dp, LOGO_HEIGHT.dp).testTag(logo),
                            )
                        }
                    }
                }
            }
            try {
                waitUntil(timeoutMillis = 10_000) {
                    LOGOS.keys.all { lettering(it, background) != null }
                }
            } finally {
                val image = onRoot().captureToImage()
                Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
                    ?.let { File(out, "logo-ink.png").writeBytes(it.bytes) }
            }
            for ((logo, original) in LOGOS) {
                val ink = requireNotNull(lettering(logo, background))
                val contrast = contrastOf(ink, background)
                assertTrue(contrast >= 3.0, "$logo reads: $ink on $background, $contrast:1")
                if (logo == "white") assertTrue(contrastOf(ink, Color(original)) < 1.1, "white stays white: $ink")
                if (logo == "red") assertTrue(ink.red > ink.green + 0.15f, "red stays red: $ink")
            }
        }

    @Test
    fun `the shadow follows the lettering over bright artwork`() = runDesktopComposeUiTest(800, 200) {
        setContent {
            QuayTheme {
                val page = MaterialTheme.colorScheme.background
                // Snow in the artwork behind a hero's logo, where its scrim has worn thin.
                Box(Modifier.fillMaxSize().background(SNOW).padding(40.dp)) {
                    for (logo in listOf(CHRISTMAS, "white")) {
                        TitleLogoImage(
                            url = "https://image.tmdb.org/t/p/w500/$logo.png",
                            contentDescription = logo,
                            background = page,
                            modifier = Modifier.offset(x = if (logo == "white") 420.dp else 0.dp)
                                .size(LOGO_WIDTH.dp, LOGO_HEIGHT.dp).testTag(logo),
                        )
                    }
                }
            }
        }
        val at = { logo: String, x: Int, y: Int -> onNodeWithTag(logo).captureToImage().toPixelMap()[x, y] }
        // Until a logo is loaded and inked, the snow alone shows where its strokes will be.
        waitUntil(timeoutMillis = 10_000) {
            val red = at(CHRISTMAS, STROKE_X, STROKE_Y)
            val green = at(CHRISTMAS, END_X, END_Y)
            red.red > red.green + 0.15f && green.green > green.red + 0.1f &&
                contrastOf(at("white", STROKE_X, STROKE_Y), Color.White) < 1.02
        }
        waitForIdle()
        try {
            // Below the short top line, inside the bounds of the full logo.
            val gap = at(CHRISTMAS, GAP_X, GAP_Y)
            assertTrue(contrastOf(gap, SNOW) < 1.2, "the art shows through the gap between letters: $gap")
            // The green "2" at the logo's far right end, against what is drawn beside it, by its middle and its top.
            for ((stroke, beside) in listOf(Pair(END_X to END_Y, 284 to END_Y), Pair(END_X to 6, END_X to 2))) {
                val green = at(CHRISTMAS, stroke.first, stroke.second)
                val ground = at(CHRISTMAS, beside.first, beside.second)
                val contrast = contrastOf(green, ground)
                assertTrue(contrast >= 3.0, "the green reads at its end: $green on $ground, $contrast:1")
            }
            val red = at(CHRISTMAS, STROKE_X, STROKE_Y)
            assertTrue(contrastOf(red, Color(RED)) < 1.05, "the red lettering keeps its original colour: $red")
            val white = at("white", GAP_X, GAP_Y)
            assertTrue(contrastOf(white, SNOW) < 1.1, "a logo that reads keeps the artwork behind it: $white")
        } finally {
            val image = onRoot().captureToImage()
            Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
                ?.let { File(out, "logo-shadow.png").writeBytes(it.bytes) }
        }
    }

    /** The colour of [logo]'s lettering as drawn: its most common colour that is not the page; null before it shows. */
    private fun androidx.compose.ui.test.ComposeUiTest.lettering(logo: String, background: Color): Color? {
        val pixels = onNodeWithTag(logo).captureToImage().toPixelMap()
        val counts = mutableMapOf<Color, Int>()
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (contrastOf(pixel, background) > 1.05) counts[pixel] = (counts[pixel] ?: 0) + 1
            }
        }
        // The lettering, not its anti-aliased edges: a solid colour over many pixels.
        return counts.maxByOrNull { it.value }?.takeIf { it.value > MIN_LETTERING }?.key
    }

    private object LogoFetcher {
        object Factory : Fetcher.Factory<Uri> {
            override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = Fetcher {
                val name = data.toString().substringAfterLast('/').substringBefore('.')
                val logo = if (name == CHRISTMAS) christmas() else logo(LOGOS.getValue(name))
                ImageFetchResult(logo, false, DataSource.MEMORY)
            }
        }

        /**
         * Block lettering in [color] on a transparent canvas, as a TMDB logo is: two lines of letter-sized strokes,
         * drawn as shapes so the test needs no font.
         */
        private fun logo(color: Long): coil3.Image = draw { line, _ -> color.takeIf { line < 2 } }

        /**
         * "Your Christmas or Mine 2" in its own colours: red lettering, then a dark green word ending the first line
         * and a tall green "2" at the logo's far right end.
         */
        private fun christmas(): coil3.Image = draw { line, letter ->
            when {
                line == 2 -> GREEN
                line == 0 && letter >= 6 -> GREEN
                else -> RED
            }
        }

        /**
         * Block letters, nine on the first line and five on the second, each in the colour [colour] gives it (none
         * for no letter), and line 2 a bar the logo's height at its right end.
         */
        private fun draw(colour: (line: Int, letter: Int) -> Long?): coil3.Image {
            val surface = Surface.makeRasterN32Premul(LOGO_WIDTH * 2, LOGO_HEIGHT * 2)
            for ((line, letters) in listOf(9, 5).withIndex()) {
                for (letter in 0 until letters) {
                    val inked = colour(line, letter) ?: continue
                    val paint = Paint().apply { color = inked.toInt() }
                    val left = 16f + letter * 60f
                    val top = 16f + line * 72f
                    surface.canvas.drawRect(Rect.makeXYWH(left, top, 12f, 56f), paint)
                    surface.canvas.drawRect(Rect.makeXYWH(left, top, 44f, 12f), paint)
                    surface.canvas.drawRect(Rect.makeXYWH(left, top + 44f, 44f, 12f), paint)
                }
            }
            colour(2, 0)?.let { bar ->
                surface.canvas.drawRect(Rect.makeLTRB(572f, 8f, 596f, 152f), Paint().apply { color = bar.toInt() })
            }
            val bitmap = Bitmap()
            bitmap.allocN32Pixels(LOGO_WIDTH * 2, LOGO_HEIGHT * 2)
            surface.makeImageSnapshot().readPixels(bitmap, 0, 0)
            bitmap.setImmutable()
            return bitmap.asImage()
        }
    }

    private companion object {
        val LOGOS = mapOf("black" to 0xFF000000, "red" to 0xFF5A0A0A, "white" to 0xFFFFFFFF)
        const val LOGO_WIDTH = 300
        const val LOGO_HEIGHT = 80
        const val MIN_LETTERING = 200

        /** "Your Christmas or Mine 2"'s colours, as TMDB's logo has them. */
        const val CHRISTMAS = "christmas"
        const val RED = 0xFFC5042F
        const val GREEN = 0xFF064A0D
        val SNOW = Color(0xFFE8EEF2)

        /** A gap inside the full logo bounds, below the short top line. */
        const val GAP_X = 260
        const val GAP_Y = 55

        /** A point on the first letter's stroke, and on the Christmas logo's green "2" at its right end. */
        const val STROKE_X = 11
        const val STROKE_Y = 22
        const val END_X = 293
        const val END_Y = 40
    }
}
