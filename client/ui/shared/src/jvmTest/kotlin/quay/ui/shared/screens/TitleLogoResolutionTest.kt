package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.ImageRequest
import coil3.request.Options
import okio.Buffer
import okio.FileSystem
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import quay.ui.theme.QuayTheme
import java.io.File
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The hero's title logo on a 3× screen, where it is drawn up to 1140 pixels wide: it loads TMDB's 1280-pixel logo,
 * decoded down to the space it is drawn in rather than scaled up from a 500-pixel one, and a logo TMDB has as an SVG
 * is drawn from the SVG instead of falling back to the title's name.
 */
@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
class TitleLogoResolutionTest {
    private val out = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "logos").apply { mkdirs() }
    private val requested = Collections.synchronizedList(mutableListOf<String>())
    private val decoded = Collections.synchronizedMap(mutableMapOf<String, Pair<Int, Int>>())

    @BeforeTest
    fun useLogos() {
        SingletonImageLoader.setUnsafe(
            // Built as the apps build theirs: Coil adds coil-svg's decoder by itself.
            ImageLoader.Builder(PlatformContext.INSTANCE)
                .components { add(tmdbLogos) }
                .eventListener(
                    object : EventListener() {
                        override fun decodeEnd(
                            request: ImageRequest,
                            decoder: Decoder,
                            options: Options,
                            result: DecodeResult?,
                        ) {
                            result?.let { decoded[request.data.toString()] = it.image.width to it.image.height }
                        }
                    },
                )
                .build(),
        )
    }

    @AfterTest
    fun reset() = SingletonImageLoader.reset()

    @Test
    fun `the hero logo loads large enough for a 3x screen, and an SVG logo is drawn`() =
        runDesktopComposeUiTest(WIDTH, HEIGHT) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(DENSITY)) {
                    QuayTheme {
                        Column(
                            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            TitleLogo(
                                "Raster Show",
                                "/raster.png",
                                large = true,
                                centered = false,
                                Modifier.testTag(PNG),
                            )
                            TitleLogo(
                                "Vector Show",
                                "/vector.svg",
                                large = true,
                                centered = false,
                                Modifier.testTag(SVG),
                            )
                        }
                    }
                }
            }
            try {
                waitUntil(timeoutMillis = 20_000) { decoded.size == 2 && lit(PNG) > MIN_LIT && lit(SVG) > MIN_LIT }
            } finally {
                val image = onRoot().captureToImage()
                Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
                    ?.let { File(out, "logo-resolution-3x.png").writeBytes(it.bytes) }
            }
            assertEquals(
                setOf("$TMDB/w1280/raster.png", "$TMDB/w1280/vector.svg"),
                requested.toSet(),
                "logos load at 1280 pixels",
            )
            // The large hero logo is drawn at most 380 × 120 dp: 1140 × 360 pixels here.
            val (maxWidth, maxHeight) = (380 * DENSITY).toInt() to (120 * DENSITY).toInt()
            for ((url, size) in decoded) {
                val (width, height) = size
                assertTrue(width <= maxWidth && height <= maxHeight, "$url is decoded no larger than drawn: $size")
                assertTrue(width > OLD_WIDTH, "$url is decoded sharper than the old 500-pixel logo: $size")
            }
            onAllNodesWithText("Vector Show").assertCountEquals(0)
            onAllNodesWithText("Raster Show").assertCountEquals(0)
        }

    /**
     * How many of [tag]'s pixels are the logo's white lettering: none while the logo has no size. It can be decoded and
     * not laid out yet, and there is no picture of nothing ("Can't wrap nullptr").
     */
    private fun ComposeUiTest.lit(tag: String): Int {
        val logo = onNodeWithTag(tag)
        if (logo.fetchSemanticsNode().boundsInWindow.isEmpty) return 0
        val pixels = logo.captureToImage().toPixelMap()
        var count = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (pixel.red > LIT && pixel.green > LIT && pixel.blue > LIT) count++
            }
        }
        return count
    }

    /**
     * TMDB's image server: a PNG logo at a size (`w500`) is no wider than that size, its `original` is larger still,
     * and an SVG logo is the SVG at every size.
     */
    private val tmdbLogos = object : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = Fetcher {
            val url = data.toString()
            requested += url
            val size = url.removePrefix("$TMDB/").substringBefore('/')
            val (bytes, mimeType) = when {
                url.endsWith(".svg") -> SVG_LOGO.encodeToByteArray() to "image/svg+xml"
                size == "original" -> pngLogo(ORIGINAL_WIDTH) to "image/png"
                else -> pngLogo(size.removePrefix("w").toInt()) to "image/png"
            }
            SourceFetchResult(
                ImageSource(Buffer().write(bytes), FileSystem.SYSTEM),
                mimeType,
                DataSource.NETWORK,
            )
        }
    }

    /** White block lettering on a transparent canvas [width] pixels wide, encoded as TMDB serves it. */
    private fun pngLogo(width: Int): ByteArray {
        val height = width / 4
        val surface = Surface.makeRasterN32Premul(width, height)
        val paint = Paint().apply { color = 0xFFFFFFFF.toInt() }
        val unit = width / 40f
        for (letter in 0 until 8) {
            val left = unit + letter * 5 * unit
            surface.canvas.drawRect(Rect.makeXYWH(left, unit, unit, 8 * unit), paint)
            surface.canvas.drawRect(Rect.makeXYWH(left, unit, 4 * unit, unit), paint)
            surface.canvas.drawRect(Rect.makeXYWH(left, 8 * unit, 4 * unit, unit), paint)
        }
        return requireNotNull(surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)).bytes
    }

    private companion object {
        const val TMDB = "https://image.tmdb.org/t/p"
        const val PNG = "png"
        const val SVG = "svg"
        const val DENSITY = 3f
        const val WIDTH = 1200
        const val HEIGHT = 900
        const val ORIGINAL_WIDTH = 3600
        const val OLD_WIDTH = 500
        const val LIT = 0.9f
        const val MIN_LIT = 2000

        /** The same lettering as an SVG, as TMDB has some logos. */
        val SVG_LOGO = buildString {
            append("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 100" width="400" height="100">""")
            for (letter in 0 until 8) {
                val left = 10 + letter * 50
                append("""<rect x="$left" y="10" width="10" height="80" fill="#fff"/>""")
                append("""<rect x="$left" y="10" width="40" height="10" fill="#fff"/>""")
                append("""<rect x="$left" y="80" width="40" height="10" fill="#fff"/>""")
            }
            append("</svg>")
        }
    }
}
