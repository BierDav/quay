package quay.ui.shared.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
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
import quay.data.model.EpisodeId
import quay.data.model.ShowEpisode
import quay.data.model.LocalizedText
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.ui.theme.QuayTheme
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import coil3.Image as CoilImage
import org.jetbrains.skia.Rect as SkiaRect

/** Records what a card's menu asked for, in place of the API and the player. */
private class RecordingTitleActions : TitleActions {
    val calls = mutableListOf<String>()
    override var preferencesLoaded = true

    override fun libraryId(ref: TitleRef): String? = (ref as? TitleRef.Library)?.titleId

    override fun preference(titleId: String): TitlePreference? = null

    override fun open(ref: TitleRef) {
        calls += "open ${libraryId(ref)}"
    }

    override fun play(ref: TitleRef, name: String, fromStart: Boolean) {
        calls += "play ${libraryId(ref)} fromStart=$fromStart"
    }

    override fun setWatchlisted(ref: TitleRef, watchlisted: Boolean) {
        calls += "watchlist ${libraryId(ref)} $watchlisted"
    }

    override fun setWatched(ref: TitleRef, watched: Boolean) {
        calls += "watched ${libraryId(ref)} $watched"
    }

    override fun setEpisodeWatched(titleId: String, episodeId: String, watched: Boolean) {
        calls += "episode watched $episodeId $watched"
    }
}

@OptIn(ExperimentalTestApi::class)
class CardMenuTest {
    private val screenshots =
        File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "cards").apply { mkdirs() }
    private val actions = RecordingTitleActions()

    @BeforeTest
    fun useFakeArtwork() {
        val artwork = bandedArtwork()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(FixedFetcher.Factory(artwork)) }.build(),
        )
    }

    @AfterTest
    fun resetArtwork() = SingletonImageLoader.reset()

    @Test
    fun `a right-click in a wide window opens a menu at the pointer`() = renderCards(WIDE_WIDTH, WIDE_HEIGHT) {
        val card = onNodeWithTag("card-1").fetchSemanticsNode().boundsInRoot
        val click = Offset(70f, 40f)
        onNodeWithTag("card-1").performMouseInput { rightClick(click) }
        waitForIdle()
        onNodeWithText("Add to watchlist").assertIsDisplayed()
        onNodeWithText("Resume").assertIsDisplayed()
        onNodeWithText("Play from start").assertIsDisplayed()
        assertTrue(onAllNodesWithTag("card-menu-sheet").fetchSemanticsNodes().isEmpty(), "a wide window got a sheet")
        val menu = onNodeWithTag("card-menu").fetchSemanticsNode().boundsInWindow
        val pointer = Offset(card.left + click.x, card.top + click.y)
        assertTrue(
            abs(menu.left - pointer.x) <= 2f && abs(menu.top - pointer.y) <= 2f,
            "menu opened at ${menu.topLeft}, pointer at $pointer",
        )
        // The right-click opened the menu without clicking the card.
        assertTrue(actions.calls.isEmpty(), "right-click also clicked: ${actions.calls}")
        captureWindow("menu-wide")
    }

    @Test
    fun `a right-click in a narrow window opens a bottom sheet`() = renderCards(NARROW_WIDTH, NARROW_HEIGHT) {
        onNodeWithTag("card-0").performMouseInput { rightClick(Offset(60f, 40f)) }
        waitForIdle()
        onNodeWithTag("card-menu-sheet").assertIsDisplayed()
        onNodeWithText("Add to watchlist").assertIsDisplayed()
        assertTrue(onAllNodesWithTag("card-menu").fetchSemanticsNodes().isEmpty(), "a narrow window got a menu")
        val sheet = onNodeWithTag("card-menu-sheet").fetchSemanticsNode().boundsInWindow
        assertTrue(sheet.bottom >= NARROW_HEIGHT * 0.9f, "the sheet should rest on the bottom edge: $sheet")
        captureWindow("menu-sheet")
    }

    @Test
    fun `a long-press on touch opens the actions`() = renderCards(WIDE_WIDTH, WIDE_HEIGHT) {
        onNodeWithTag("card-0").performTouchInput { longClick(Offset(60f, 40f)) }
        waitForIdle()
        onNodeWithText("Open details").assertIsDisplayed()
        assertTrue(actions.calls.isEmpty(), "the long-press also clicked: ${actions.calls}")
    }

    @Test
    fun `Shift+F10 on a focused card opens its actions`() = renderCards(WIDE_WIDTH, WIDE_HEIGHT) {
        onNodeWithTag("card-2").requestFocus()
        onNodeWithTag("card-2").performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.F10) } }
        waitForIdle()
        onNodeWithText("Open details").assertIsDisplayed()
    }

    @Test
    fun `picking Add to watchlist adds that title`() = renderCards(WIDE_WIDTH, WIDE_HEIGHT) {
        onNodeWithTag("card-1").performMouseInput { rightClick(Offset(60f, 40f)) }
        waitForIdle()
        onNodeWithText("Add to watchlist").performClick()
        waitForIdle()
        assertEquals(listOf("watchlist title-1 true"), actions.calls)
        assertTrue(onAllNodesWithTag("card-menu").fetchSemanticsNodes().isEmpty(), "the menu stayed open")
    }

    @Test
    fun `watchlist and watched wait for the profile's preferences`() {
        actions.preferencesLoaded = false
        renderCards(WIDE_WIDTH, WIDE_HEIGHT) {
            onNodeWithTag("card-1").performMouseInput { rightClick(Offset(60f, 40f)) }
            waitForIdle()
            onNodeWithText("Open details").assertIsDisplayed()
            assertTrue(onAllNodesWithText("Add to watchlist").fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText("Mark as watched").fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun `an episode without a video still opens its actions on long-press, but a click plays nothing`() =
        runDesktopComposeUiTest(WIDE_WIDTH, WIDE_HEIGHT, testTimeout = 3.minutes) {
            val played = mutableListOf<String>()
            setContent {
                CompositionLocalProvider(LocalTitleActions provides actions) {
                    QuayTheme {
                        Surface(Modifier.fillMaxSize()) {
                            EpisodeCard(
                                titleId = "title-0",
                                episode = ShowEpisode(
                                    id = EpisodeId("episode-1"),
                                    titleId = TitleId("title-0"),
                                    seasonNumber = 1,
                                    episodeNumber = 1,
                                    name = LocalizedText(en = "Pilot"),
                                    still = "/still-0.jpg",
                                    airDate = null,
                                    runtimeMinutes = 58,
                                    videoId = null,
                                    live = false,
                                ),
                                epProgress = null,
                                epDownload = null,
                                language = "en",
                                onDownload = null,
                                play = { video, _, _, _ -> played += video },
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Pilot", useUnmergedTree = true).performClick()
            waitForIdle()
            assertTrue(played.isEmpty(), "an episode without a video played: $played")
            onNodeWithText("Pilot", useUnmergedTree = true).performTouchInput { longClick(center) }
            waitForIdle()
            onNodeWithText("Mark as watched").performClick()
            waitForIdle()
            assertEquals(listOf("episode watched episode-1 true"), actions.calls)
        }

    @Test
    fun `screen readers get the same actions`() = renderCards(WIDE_WIDTH, WIDE_HEIGHT) {
        val custom = onNodeWithTag("card-0").fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions)
        assertEquals(
            listOf("Resume", "Play from start", "Open details", "Add to watchlist", "Mark as watched"),
            custom?.map { it.label },
        )
        custom!!.first { it.label == "Mark as watched" }.action()
        assertEquals(listOf("watched title-0 true"), actions.calls)
    }

    private fun renderCards(width: Int, height: Int, checks: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width, height, testTimeout = 3.minutes) {
            setContent {
                CompositionLocalProvider(LocalTitleActions provides actions) {
                    QuayTheme {
                        Surface(Modifier.fillMaxSize()) {
                            LazyRow(
                                modifier = Modifier.padding(top = 24.dp),
                                contentPadding = PaddingValues(horizontal = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(List(3) { menuEntry(it) }) { index, entry ->
                                    ContinueWatchingCard(
                                        entry = entry,
                                        language = "en",
                                        onClick = { actions.calls += "click ${entry.title.id.value}" },
                                        modifier = Modifier.width(232.dp).testTag("card-$index"),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()
            checks()
        }

    /** Captures the whole window, popups and sheets included. */
    private fun ComposeUiTest.captureWindow(name: String) {
        val image = (this as SkikoComposeUiTest).captureToImage()
        val png = Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
    }

    private companion object {
        const val WIDE_WIDTH = 1000
        const val WIDE_HEIGHT = 560
        const val NARROW_WIDTH = 400
        const val NARROW_HEIGHT = 760
    }
}

private fun menuEntry(index: Int) = ContinueWatchingItem(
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
    progressFraction = 0.4f,
    nextEpisodeHint = "S1 E1 · Pilot",
)

private class FixedFetcher(private val image: CoilImage) : Fetcher {
    override suspend fun fetch() = ImageFetchResult(image, false, DataSource.MEMORY)

    class Factory(private val image: CoilImage) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = FixedFetcher(image)
    }
}

private fun bandedArtwork(width: Int = 780, height: Int = 440): CoilImage {
    val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(width, height)
    val paint = Paint()
    val colors = listOf(0xFF2E5E4E, 0xFF8A6A2E, 0xFF3D4A7A, 0xFF7A3D4A).map { it.toInt() }
    for (band in 0 until width step 60) {
        paint.color = colors[(band / 60) % colors.size]
        surface.canvas.drawRect(SkiaRect.makeXYWH(band.toFloat(), 0f, 60f, height.toFloat()), paint)
    }
    val bitmap = Bitmap()
    bitmap.allocN32Pixels(width, height)
    surface.makeImageSnapshot().readPixels(bitmap, 0, 0)
    bitmap.setImmutable()
    return bitmap.asImage()
}
