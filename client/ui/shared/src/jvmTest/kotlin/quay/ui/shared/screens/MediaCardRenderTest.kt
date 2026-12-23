package quay.ui.shared.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import quay.data.model.EpisodeId
import quay.data.model.LocalizedText
import quay.data.model.ShowEpisode
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.VideoId
import quay.ui.shared.ArtworkPreviews
import quay.ui.shared.LocalArtwork
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tv.LocalTvMode
import quay.ui.theme.QuayTheme
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import androidx.compose.foundation.layout.Row as EpisodeRow
import coil3.Image as CoilImage
import org.jetbrains.skia.Rect as SkiaRect

private const val HINT = "S1 E1 · Pilot"
private const val CARD_WIDTH = 232
private const val GAP = 12
private const val EDGE = 20
private const val CARDS = 3
private const val TIGHT_GAP = 2

/** How much of the hint's start to compare: a little more than the card corners' 20 dp radius. */
private const val CORNER_PROBE = 24

/** The densities and font scales the Mac, web and phones render at, including enlarged text. */
private val SCALES = listOf(1f to 1f, 1.5f to 1f, 2f to 1f, 1f to 1.3f, 2f to 1.3f)

@OptIn(ExperimentalTestApi::class)
class MediaCardRenderTest {
    private val screenshots =
        File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "cards").apply { mkdirs() }

    @BeforeTest
    fun useFakeArtwork() {
        val artwork = stripedArtwork()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(StaticFetcher.Factory(artwork)) }.build(),
        )
    }

    @AfterTest
    fun resetArtwork() = SingletonImageLoader.reset()

    @Test
    fun announcedEpisodesShowTheDateAndBlurTheShowsArtwork() {
        for (tv in listOf(false, true)) {
            runDesktopComposeUiTest(492, 210, testTimeout = 3.minutes) {
                val played = mutableListOf<String>()
                val normal = ShowEpisode(
                    id = EpisodeId("episode-4"),
                    titleId = TitleId("show"),
                    seasonNumber = 3,
                    episodeNumber = 4,
                    name = LocalizedText(en = "Episode 4"),
                    still = "/frame.jpg",
                    airDate = "2020-12-16",
                    runtimeMinutes = 48,
                    videoId = VideoId("video-4"),
                    live = false,
                )
                val upcoming = normal.copy(
                    id = EpisodeId("episode-5"),
                    episodeNumber = 5,
                    name = LocalizedText(en = "A Village for Lydia"),
                    still = null,
                    airDate = "2099-12-23",
                    videoId = null,
                )
                setContent {
                    CompositionLocalProvider(LocalTvMode provides tv, LocalDensity provides Density(1f)) {
                        QuayTheme {
                            Surface(Modifier.fillMaxSize()) {
                                EpisodeRow(
                                    Modifier.padding(20.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    for (episode in listOf(normal, upcoming)) {
                                        EpisodeCard(
                                            titleId = "show",
                                            episode = episode,
                                            epProgress = null,
                                            epDownload = null,
                                            language = "en",
                                            onDownload = null,
                                            play = { video, _, _, _ -> played += video },
                                            showArtwork = titleArtworkUrl(sampleEntry(0).title),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                onNodeWithText("Coming Dec 23", useUnmergedTree = true).assertExists()
                onNodeWithText("Unavailable", useUnmergedTree = true).assertDoesNotExist()
                // The same bands are sharp on the still and softened on the fallback. Wait for both Coil requests.
                waitUntil(timeoutMillis = 10_000) {
                    val pixels = onRoot().captureToImage().toPixelMap()
                    val fallbackRed = (272 until 442).maxOf { x -> pixels[x, 70].red }
                    pixels.edgeContrast(40) > 0.34f && fallbackRed > (if (tv) 0.34f else 0.21f)
                }
                val frame = onRoot().captureToImage()
                val mode = if (tv) "tv" else "desktop"
                val png = Image.makeFromBitmap(frame.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
                File(screenshots, "episode-release-$mode.png").writeBytes(requireNotNull(png).bytes)
                val pixels = frame.toPixelMap()
                val ratio = pixels.edgeContrast(272) / pixels.edgeContrast(40)
                if (tv) {
                    assertTrue(ratio in 0.4f..0.85f, "TV should only dim the image, got $ratio")
                } else {
                    assertTrue(ratio < 0.3f, "Expected blurred edges, got $ratio")
                }
                onNodeWithText("A Village for Lydia", useUnmergedTree = true).performClick()
                onNodeWithText("Episode 4", useUnmergedTree = true).performClick()
                waitForIdle()
                assertEquals(listOf("video-4"), played)
            }
        }
    }

    /** The strongest change in red across a stripe, away from the rounded corners and the badge. */
    private fun PixelMap.edgeContrast(start: Int): Float = (start until start + 170).maxOf { x ->
        abs(this[x, 70].red - this[x + 2, 70].red)
    }

    @Test
    fun loadingCardsShowDistinctBlurHashes() {
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(WaitingFetcher) }.build(),
        )
        val previews = ArtworkPreviews { path ->
            when (path) {
                "/still-0.jpg" -> "LEHV6nWB2yk8pyo0adR*.7kCMdnj"
                "/still-1.jpg" -> "LiE_8|2ZwxW=r2WWjtf7g0fQfQfQ"
                "/still-2.jpg" -> "Tx9A4tOqo1hqagfQgJfjfQjJa|fQ"
                else -> null
            }
        }
        renderRow(1f, 1f, previews = previews) {
            waitUntil(timeoutMillis = 10_000) {
                (0 until CARDS).all { previews.cached("/still-$it.jpg") != null }
            }
            waitForIdle()
            capture("loading-blurhash")
            val pixels = onRoot().captureToImage().toPixelMap()
            val centers = (0 until CARDS).map { index ->
                val bounds = onNodeWithTag("card-$index").laidOutBounds()
                pixels[bounds.center.x.toInt(), bounds.top.toInt() + 50]
            }
            assertTrue(centers[0].blue > 0.4f, "expected the pale landscape preview, got $centers")
            assertTrue(centers[1].blue > centers[1].green, "expected the purple preview, got $centers")
            assertTrue(centers[2].green > centers[2].red, "expected the teal preview, got $centers")
            assertEquals(CARDS, centers.distinct().size)
        }
    }

    @Test
    fun `the episode line of a Continue watching card is never cut, at any density or font scale`() {
        for ((density, fontScale) in SCALES) {
            renderRow(density, fontScale) {
                val card = onNodeWithTag("card-0").laidOutBounds()
                val hint = onAllNodesWithText(HINT, useUnmergedTree = true)[0]
                val laidOut = hint.laidOutBounds()
                val visible = hint.fetchSemanticsNode().boundsInRoot
                val scale = "at ${density}x, font ${fontScale}x"
                assertTrue(laidOut.top >= card.top && laidOut.bottom <= card.bottom, "hint outside the card $scale")
                assertTrue(laidOut.left >= card.left && laidOut.right <= card.right, "hint outside the card $scale")
                assertEquals(laidOut, visible, "hint clipped $scale")

                // Rounded corners clip in pixels, not bounds: the start of the hint, where a card's bottom corner
                // falls, must draw as much ink in the card as the same line drawn on its own.
                val pixels = onRoot().captureToImage().toPixelMap()
                val reference = onNodeWithTag("reference").fetchSemanticsNode().boundsInRoot
                val corner = CORNER_PROBE * density
                val inCard = ink(pixels, visible.copy(right = visible.left + corner))
                val alone = ink(pixels, reference.copy(right = reference.left + corner))
                assertTrue(alone > 0, "reference line drew nothing $scale")
                assertTrue(
                    inCard >= alone * 0.98f,
                    "hint drew $inCard ink pixels in the card but $alone on its own $scale",
                )
            }
        }
    }

    @Test
    fun `cards lift on hover, squish on press and ring on focus, without clipping in the row`() {
        for ((density, fontScale) in SCALES) {
            val suffix = "${density}x" + if (fontScale != 1f) "-font$fontScale" else ""
            renderRow(density, fontScale) {
                capture("rest-$suffix")
                // The first and last cards sit against the row's edges: lifting must not cut them off there.
                onNodeWithTag("card-0").performMouseInput { moveTo(center) }
                capture("hover-first-$suffix")
                onNodeWithTag("card-${CARDS - 1}").performMouseInput { moveTo(center) }
                capture("hover-last-$suffix")
                onNodeWithTag("card-1").performMouseInput { moveTo(center) }
                capture("hover-$suffix")
                onNodeWithTag("card-1").performMouseInput { press() }
                capture("pressed-$suffix")
                onNodeWithTag("card-1").performMouseInput {
                    release()
                    moveTo(Offset(-10f, -10f))
                }
                onNodeWithTag("card-1").requestFocus()
                capture("focused-$suffix")
            }
        }
    }

    @OptIn(InternalComposeTracingApi::class)
    @Test
    fun `hovering a card animates without recomposing it`() {
        val compositions = mutableListOf<String>()
        Composer.setTracer(
            object : CompositionTracer {
                override fun isTraceInProgress() = true

                override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                    compositions += info.substringBefore(" (")
                }

                override fun traceEventEnd() = Unit
            },
        )
        try {
            renderRow(1f, 1f) {
                mainClock.autoAdvance = false
                compositions.clear()
                onNodeWithTag("card-1").performMouseInput { moveTo(center) }
                repeat(40) { mainClock.advanceTimeByFrame() }
                onNodeWithTag("card-1").performMouseInput { press() }
                repeat(20) { mainClock.advanceTimeByFrame() }
                val cards = compositions.filter { name ->
                    listOf("ContinueWatchingCard", "CardArtwork", "CardText", "WatchProgressBar")
                        .any { name.endsWith(".$it") }
                }
                assertTrue(cards.isEmpty(), "hover and press recomposed: $cards")
            }
        } finally {
            Composer.setTracer(
                object : CompositionTracer {
                    override fun isTraceInProgress() = false

                    override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) = Unit

                    override fun traceEventEnd() = Unit
                },
            )
        }
    }

    /**
     * A Continue watching row of [CARDS] cards filling the window edge to edge, as on Home, with the episode line
     * drawn on its own underneath as a reference.
     */
    @Test
    fun `hovering a card zooms only its image, never its frame over the next card`() {
        // Each card gets its own solid colour, and the cards sit 2 dp apart: a frame that grew on hover would cover
        // the gap and the next card's edge.
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(SolidFetcher.Factory) }.build(),
        )
        renderRow(1f, 1f, gap = TIGHT_GAP) {
            val middle = onNodeWithTag("card-1").laidOutBounds()
            val next = onNodeWithTag("card-2").laidOutBounds()
            val y = middle.top + CARD_WIDTH * 9f / 16f / 2f
            // Inside the next card, 2 px past its left edge, halfway down the artwork; and inside the hovered card.
            val probe = Offset(next.left + 2f, y)
            val inside = Offset(middle.left + 4f, y)
            fun at(point: Offset): Color = onRoot().captureToImage().toPixelMap()[point.x.toInt(), point.y.toInt()]
            // The artwork fades in on Coil's clock. Wait for the stills before testing their geometry.
            waitUntil(timeoutMillis = 5_000) {
                at(probe).blue > 0.75f && at(inside).green > 0.65f
            }
            assertCard(2, at(probe), "at rest the next card shows")
            onNodeWithTag("card-1").performMouseInput { moveTo(center) }
            waitForIdle()
            assertCard(2, at(probe), "the hovered card's frame should stay in place, the next card still showing")
            assertCard(1, at(inside), "the hovered card's image should still fill its own frame")
        }
    }

    /** Asserts that the card whose colour [actual] is nearest to is card [expected]. */
    private fun assertCard(expected: Int, actual: Color, message: String) {
        val nearest = SOLID_COLORS.indices.minBy { index ->
            val c = SOLID_COLORS[index]
            abs(c.red - actual.red) + abs(c.green - actual.green) + abs(c.blue - actual.blue)
        }
        assertEquals(expected, nearest, "$message (pixel $actual)")
    }

    private fun renderRow(
        density: Float,
        fontScale: Float,
        gap: Int = GAP,
        previews: ArtworkPreviews? = null,
        checks: ComposeUiTest.() -> Unit,
    ) {
        val widthDp = EDGE * 2 + CARD_WIDTH * CARDS + gap * (CARDS - 1)
        val heightDp = 320
        runDesktopComposeUiTest(
            (widthDp * density).roundToInt(),
            (heightDp * density).roundToInt(),
            testTimeout = 3.minutes,
        ) {
            setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(density, fontScale),
                    LocalArtwork provides previews,
                ) {
                    QuayTheme { Surface(Modifier.fillMaxSize()) { Row(gap) } }
                }
            }
            waitForIdle()
            checks()
        }
    }

    @Composable
    private fun Row(gap: Int) {
        Box(Modifier.fillMaxSize()) {
            LazyRow(
                modifier = Modifier.padding(top = 24.dp),
                contentPadding = PaddingValues(horizontal = EDGE.dp),
                horizontalArrangement = Arrangement.spacedBy(gap.dp),
            ) {
                itemsIndexed(List(CARDS) { sampleEntry(it) }) { index, entry ->
                    ContinueWatchingCard(
                        entry = entry,
                        language = "en",
                        onClick = {},
                        modifier = Modifier.width(CARD_WIDTH.dp).testTag("card-$index"),
                    )
                }
            }
            BasicText(
                text = HINT,
                style = MaterialTheme.typography.bodySmall,
                color = { Color(0xFFBDBDBD) },
                modifier = Modifier.padding(start = 28.dp, top = 270.dp).testTag("reference"),
            )
        }
    }

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "continue-watching-$name.png").writeBytes(requireNotNull(png).bytes)
    }
}

/** Where a node is laid out in the window, in pixels, before any clipping. */
private fun SemanticsNodeInteraction.laidOutBounds(): Rect {
    val coordinates = fetchSemanticsNode().layoutInfo.coordinates
    return Rect(coordinates.positionInRoot(), coordinates.size.toSize())
}

/** Bright text pixels inside [bounds]; the page and card background are near black. */
private fun ink(pixels: PixelMap, bounds: Rect): Int {
    var count = 0
    for (y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.roundToInt().coerceAtMost(pixels.height)) {
        for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.roundToInt().coerceAtMost(pixels.width)) {
            val color = pixels[x, y]
            if ((color.red + color.green + color.blue) / 3f > 0.4f) count++
        }
    }
    return count
}

private fun sampleEntry(index: Int) = ContinueWatchingItem(
    title = TitleSummary(
        id = TitleId("title-$index"),
        kind = TitleKind.SHOW,
        name = LocalizedText(en = "Breaking Bad"),
        originalTitle = "Breaking Bad",
        year = 2008,
        poster = LocalizedText(),
        backdrop = "/still-$index.jpg",
        logo = LocalizedText(),
        availableCount = 1,
        slotCount = 1,
    ),
    progressFraction = 0.2f + 0.25f * index,
    nextEpisodeHint = HINT,
)

/** Solid colours for the cards' stills, by card index. */
private val SOLID_COLORS = listOf(Color(0xFFD03030), Color(0xFF30C040), Color(0xFF3050E0))

/** Paints each card's still in its own colour from [SOLID_COLORS], picked by the index in its path. */
private class SolidFetcher(private val color: Color) : Fetcher {
    override suspend fun fetch(): ImageFetchResult {
        val bitmap = Bitmap()
        bitmap.allocN32Pixels(64, 36)
        bitmap.erase(color.toArgb())
        bitmap.setImmutable()
        return ImageFetchResult(bitmap.asImage(), false, DataSource.MEMORY)
    }

    object Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher {
            val index = Regex("still-(\\d)").find(data.toString())?.groupValues?.get(1)?.toInt() ?: 0
            return SolidFetcher(SOLID_COLORS[index])
        }
    }
}

private class StaticFetcher(private val image: CoilImage) : Fetcher {
    override suspend fun fetch() = ImageFetchResult(image, false, DataSource.MEMORY)

    class Factory(private val image: CoilImage) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = StaticFetcher(image)
    }
}

/** Diagonal bands of colour, so zoom and lift show plainly in the renders. */
private fun stripedArtwork(width: Int = 780, height: Int = 440): CoilImage {
    val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(width, height)
    val paint = Paint()
    val colors = listOf(0xFF2E5E4E, 0xFF8A6A2E, 0xFF3D4A7A, 0xFF7A3D4A).map { it.toInt() }
    for (band in -height until width step 40) {
        paint.color = colors[((band + height) / 40) % colors.size]
        for (y in 0 until height step 4) {
            surface.canvas.drawRect(SkiaRect.makeXYWH((band + y).toFloat(), y.toFloat(), 40f, 4f), paint)
        }
    }
    val bitmap = Bitmap()
    bitmap.allocN32Pixels(width, height)
    surface.makeImageSnapshot().readPixels(bitmap, 0, 0)
    bitmap.setImmutable()
    return bitmap.asImage()
}

/** Keep Coil in its loading state until the test disposes the row. */
private object WaitingFetcher : Fetcher.Factory<Uri> {
    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher = object : Fetcher {
        override suspend fun fetch(): ImageFetchResult = awaitCancellation()
    }
}
