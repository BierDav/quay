package quay.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.ui.i18n.LocalQuayLanguage
import quay.ui.i18n.ResolvedLanguage
import quay.ui.shared.screens.REVIEW_CARD_TAG
import quay.ui.shared.screens.REVIEW_TEXT_TAG
import quay.ui.shared.screens.SharedTitleScreen
import quay.ui.shared.tv.LocalTvFocusHost
import quay.ui.shared.tv.TvFocusHost
import quay.ui.shared.tv.TvPageFocus
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A title page's reviews: with some, with none and when they fail, and one of them opened in full. */
@OptIn(ExperimentalTestApi::class)
internal class TitleReviewsRenderTest : SharedScreenFixture() {
    private val sizes = listOf(Triple("phone", 412, 915), Triple("narrow", 320, 640), Triple("desktop", 1280, 820))

    @BeforeTest
    fun nameTitles() = runBlocking {
        useFakeArtwork()
        name(MOVIE, "Your Christmas or Mine 2", "Two families share one Christmas in the Alps.")
        name(SHOW, "Severance", "Office workers split work from life.")
    }

    private suspend fun name(title: String, name: String, overview: String) {
        store.powerSync.execute(
            """
            UPDATE titles SET backdrop = '/b.jpg', original_title = '$name', name = '{"en":"$name"}',
                overview = '{"en":"$overview"}'
            WHERE id = '$title'
            """.trimIndent(),
        )
    }

    @Test
    fun `a film and a series show the start of each review and open it in full`() {
        platform = FakePlatform(mockApi(reviews = { REVIEWS }))
        for ((name, width, height) in sizes) {
            for ((kind, title) in listOf("film" to MOVIE, "series" to SHOW)) {
                renderReviews("reviews-$kind-$name", width, height, title, showing = "By TMDB members") {
                    capture("reviews-$kind-$name")
                    onNodeWithText("Noel Winter").assertIsDisplayed()
                    onNodeWithText("Dec 24, 2023", substring = true).assertExists()
                    onNodeWithContentDescription("8.5 out of 10").assertExists()
                    val cards = onAllNodesWithTag(REVIEW_CARD_TAG)
                    assertTrue(cards[0].getUnclippedBoundsInRoot().height < 240.dp, "$name: a long review stays a card")

                    cards[0].performClick()
                    waitForIdle()
                    capture("review-open-$kind-$name")
                    // As written: neither Markdown nor HTML is anything but text.
                    onNodeWithTag(REVIEW_TEXT_TAG).assertTextIs(LONG_REVIEW)
                    onNodeWithText("Read on TMDB").assertIsDisplayed().performClick()
                    assertEquals("https://www.themoviedb.org/review/long", platform.opened.last())
                }
            }
        }
    }

    @Test
    fun `an open review stays open when the window gets narrower and lower`() {
        platform = FakePlatform(mockApi(reviews = { REVIEWS }))
        // Past the width where the page puts its summary in a row of the list, which moves the reviews' own row.
        var size by mutableStateOf(DpSize(1280.dp, 820.dp))
        render("reviews-resized-page", 1280, 820, waitFor = "87%", content = {
            Box { Box(Modifier.size(size)) { TitlePage(MOVIE) } }
        }) {
            waitUntil(timeoutMillis = 5_000) { cardCount() > 0 }
            onNodeWithText("Noel Winter").performClick()
            waitForIdle()
            size = DpSize(700.dp, 400.dp)
            waitForIdle()
            onNodeWithTag(REVIEW_TEXT_TAG).assertIsDisplayed()
        }
    }

    @Test
    fun `a review that mentions spoilers stays hidden until it is opened`() {
        platform = FakePlatform(mockApi(reviews = { "[$SPOILER]".asItems() }))
        renderReviews("reviews-spoiler", 412, 915, MOVIE, showing = "By TMDB members") {
            capture("reviews-spoiler")
            onNodeWithText("They miss the train", substring = true).assertDoesNotExist()
            onNodeWithText("Mentions spoilers. Open it to read.").performClick()
            waitForIdle()
            onNodeWithText("They miss the train", substring = true).assertIsDisplayed()
            capture("review-open-spoiler")
        }
    }

    @Test
    fun `a title without reviews says so`() {
        for ((name, width, height) in sizes) {
            for ((kind, title) in listOf("film" to MOVIE, "series" to SHOW)) {
                val line = "No reviews to show yet."
                renderReviews("reviews-none-$kind-$name", width, height, title, showing = line) {
                    capture("reviews-none-$kind-$name")
                    onNodeWithText("Reviews").assertIsDisplayed()
                }
            }
        }
    }

    @Test
    fun `reviews that don't load leave the rest of the page alone and load on Retry`() {
        for ((name, width, height) in sizes) {
            for ((kind, title) in listOf("film" to MOVIE, "series" to SHOW)) {
                var answer: String? = null
                platform = FakePlatform(mockApi(reviews = { answer }))
                renderReviews("reviews-failed-$kind-$name", width, height, title, "The reviews didn’t load.") {
                    capture("reviews-failed-$kind-$name")
                    page().performScrollToNode(hasText("More like this"))
                    page().performScrollToNode(hasText("About"))
                    page().performScrollToNode(hasText("Retry"))
                    onNodeWithText("Retry").performClick()
                    waitForIdle()
                    onNodeWithText("The reviews didn’t load.").assertExists()
                    answer = REVIEWS
                    onNodeWithText("Retry").performClick()
                    waitUntil(timeoutMillis = 5_000) { cardCount() > 0 }
                }
            }
        }
    }

    @Test
    fun `reviews follow the chosen language`() {
        platform = FakePlatform(mockApi(reviews = { REVIEWS }))
        render("reviews-german", 412, 915, waitFor = "87%", content = {
            CompositionLocalProvider(LocalQuayLanguage provides ResolvedLanguage("de-AT", "de", "de-DE")) {
                TitlePage(MOVIE)
            }
        }) {
            page().performScrollToNode(hasText("By TMDB members", substring = true))
            waitForIdle()
            onNodeWithText("24. Dez. 2023", substring = true).assertExists()
        }
    }

    @Test
    fun `a TV remote reads a long review and goes back to its card`() {
        platform = FakePlatform(mockApi(reviews = { REVIEWS }))
        val remote = TvRemote()
        var ring: TvFocusHost? = null
        render("reviews-tv-page", 960, 540, waitFor = "87%", content = {
            TvRemoteScope(remote, onExit = {}) {
                ring = LocalTvFocusHost.current
                TvPageFocus(settled = true, holdsFocus = false) { TitlePage(MOVIE) }
            }
        }) {
            waitUntil(timeoutMillis = 5_000) { "Continue watching" in focusedText() }
            repeat(4) { if ("Noel Winter" !in focusedText()) press(Key.DirectionDown) }
            assertTrue("Noel Winter" in focusedText(), "Down reaches the first review: ${focusedText()}")
            waitUntil(timeoutMillis = 5_000) { ringBesideFocus() }
            val card = focusedBounds()
            capture("reviews-tv")

            press(Key.Enter)
            capture("review-open-tv")
            onNodeWithText("Scan to read it on TMDB").assertIsDisplayed()
            assertEquals(1, ring?.ownFocus, "the ring on the page behind is gone")
            assertEquals(0f, scrolled())
            press(Key.DirectionDown)
            val once = scrolled()
            assertTrue(once > 0f, "Down scrolls the review")
            repeat(20) { press(Key.DirectionDown) }
            assertEquals(scrollEnd(), scrolled(), "Down reaches the review's end")
            capture("review-open-tv-end")
            press(Key.DirectionUp)
            assertTrue(scrolled() < scrollEnd(), "Up scrolls back")

            runOnIdle { remote.back() }
            waitForIdle()
            assertEquals(0, onAllNodesWithTag(REVIEW_TEXT_TAG).fetchSemanticsNodes().size, "Back closes the review")
            assertEquals(0, ring?.ownFocus, "the page has its ring again")
            assertTrue("Noel Winter" in focusedText(), "and leaves focus on its card: ${focusedText()}")
            assertEquals(card, focusedBounds(), "which stands where it stood")
            waitUntil(timeoutMillis = 5_000) { ringBesideFocus() }
            capture("reviews-tv-back")
        }
    }

    @Test
    fun `a TV remote's Retry leads to the first review`() {
        var answer: String? = null
        platform = FakePlatform(mockApi(reviews = { answer }))
        render("reviews-tv-retry-page", 960, 540, waitFor = "87%", content = {
            TvRemoteScope(TvRemote(), onExit = {}) {
                TvPageFocus(settled = true, holdsFocus = false) { TitlePage(MOVIE) }
            }
        }) {
            waitUntil(timeoutMillis = 5_000) { "Continue watching" in focusedText() }
            repeat(4) { if ("Retry" !in focusedText()) press(Key.DirectionDown) }
            press(Key.Enter)
            assertTrue("Retry" in focusedText(), "Retry keeps focus when it fails again: ${focusedText()}")
            answer = REVIEWS
            press(Key.Enter)
            waitUntil(timeoutMillis = 5_000) { cardCount() > 0 }
            waitForIdle()
            assertTrue("Noel Winter" in focusedText(), "focus went to: ${focusedText()}")
        }
    }

    @Composable
    private fun TitlePage(title: String) =
        SharedTitleScreen(title, null, store, session.library, platform, onOpenTitle = {}, onBack = {})

    /** Renders [title]'s page, scrolled down to its reviews once they say [showing]. */
    private fun renderReviews(
        name: String,
        width: Int,
        height: Int,
        title: String,
        showing: String,
        checks: ComposeUiTest.() -> Unit,
    ) = render("$name-page", width, height, waitFor = "87%", content = { TitlePage(title) }) {
        page().performScrollToNode(hasText(showing, substring = true))
        page().performScrollToNode(hasText("More like this"))
        waitForIdle()
        checks()
    }

    /** The page itself, not a row on it. */
    private fun ComposeUiTest.page() = onNode(hasScrollToIndexAction() and !hasAnyAncestor(hasScrollToIndexAction()))

    private fun ComposeUiTest.cardCount() = onAllNodesWithTag(REVIEW_CARD_TAG).fetchSemanticsNodes().size

    private fun ComposeUiTest.press(key: Key) {
        // A dialog is a root of its own, on top.
        val roots = onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().lastIndex].performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.focusedText(): String = onAllNodes(isFocused()).fetchSemanticsNodes()
        .joinToString { node -> node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty() }

    private fun ComposeUiTest.focusedBounds(): Rect =
        onAllNodes(isFocused()).fetchSemanticsNodes().single().boundsInRoot

    /** Whether the remote's ring runs just left of the focused item. */
    private fun ComposeUiTest.ringBesideFocus(): Boolean {
        val item = focusedBounds()
        val x = item.left - with(density) { 5.dp.toPx() }
        return onRoot().captureToImage().toPixelMap()[x.toInt(), item.center.y.toInt()].luminance() > 0.8f
    }

    private fun ComposeUiTest.scrollRange() =
        onNodeWithTag(REVIEW_TEXT_TAG).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]

    private fun ComposeUiTest.scrolled() = scrollRange().value()

    private fun ComposeUiTest.scrollEnd() = scrollRange().maxValue()

    private fun SemanticsNodeInteraction.assertTextIs(text: String) {
        val config = fetchSemanticsNode().config
        assertEquals(text, config[SemanticsProperties.Text].single().text)
        assertTrue(SemanticsActions.OnClick !in config, "the text has nothing to open")
    }

    /** Saves the whole window, with the sheet or dialog over the page. */
    private fun ComposeUiTest.capture(name: String) {
        val png = Image.makeFromBitmap((this as SkikoComposeUiTest).captureToImage().asSkiaBitmap())
            .encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
    }

    private companion object {
        val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

        /** Long, and with the Markdown, HTML and links that TMDB's members write. */
        val LONG_REVIEW = (
            listOf(
                "**Cosy, loud and a little bit silly**, just like the first one.",
                "<b>The snow</b> is real <script>alert('hi')</script>, my blog has more: https://example.com",
            ) + List(8) {
                "The two families are booked into the wrong hotels, and the film has a good time with the mix-up. " +
                    "It never quite decides whose Christmas it wants to be, but the snow is real, the jokes mostly " +
                    "land, and the quiet scene by the tree is the best thing in it."
            }
            ).joinToString("\n\n")

        val SPOILER = review("spoiler", "holly", "2024-01-06", "8", "Spoilers! They miss the train.", spoilers = true)

        val REVIEWS = listOf(
            review("long", "Noel Winter", "2023-12-24", "8.5", LONG_REVIEW),
            review("short", "robin_the_reviewer_with_a_very_long_name", "2023-12-10", null, "Nice."),
            SPOILER,
            review("last", "Ivy", "2023-12-08", "3", "Not for me: the first film had more heart. 🎄"),
        ).toString().asItems()

        fun String.asItems() = """{"items":$this}"""

        fun review(id: String, author: String, day: String, rating: String?, text: String, spoilers: Boolean = false) =
            """{"id":"$id","author":"$author","createdAt":"${day}T12:00:00Z","spoilers":$spoilers,""" +
                (rating?.let { """"rating":$it,""" }.orEmpty()) +
                """"text":"${text.replace("\n", "\\n")}","url":"https://www.themoviedb.org/review/$id"}"""
    }
}
