package quay.ui.shared

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.UiStateStorage
import quay.ui.shared.screens.HOME_HERO_TAG
import quay.ui.shared.screens.TITLE_HERO_TAG
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The remote's way back up a page leads to its very top, also where only a button further down can take focus. */
@OptIn(ExperimentalTestApi::class)
class TvPageTopTest : TvAppTest() {
    @Test
    fun `back up at Home's button the page is at its top, and no key scrolls twice`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            val button = focusedBounds()
            val start = focusedLabel()
            assertEquals(0f, topOf(HOME_HERO_TAG))
            repeat(6) { pressOnce(Key.DirectionDown) }
            assertTrue(scrolled() > 0f && focusedLabel() != start, "down on ${focusedLabel()}")
            var ups = 0
            while (focusedLabel() != start && ups++ < MAX_KEYS) pressOnce(Key.DirectionUp)
            assertEquals(button, focusedBounds(), "the button is where it was at first")
            assertEquals(0f, topOf(HOME_HERO_TAG), "and so is the picture over it")
            capture("tv-home-top")
        }
    }

    @Test
    fun `back up at a series' button the page is at its top`() = tvTest(WIDTH) {
        openTitle()
        returnsToTop(checkNotNull(focusedBounds()))
    }

    @Test
    fun `back up at the actions of a title without a video the page is at its top`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            pressUntil(Key.DirectionDown, "Your library")
            press(Key.DirectionDown)
            press(Key.Enter)
            waitUntil("the title is open", TIMEOUT_MS) { focusedLabel() == "Back" }
            pressUntil(Key.DirectionDown, "Watchlist")
            returnsToTop(checkNotNull(focusedBounds()))
        }
    }

    @Test
    fun `a page that opens further down stays there until the remote goes up`() {
        var place = 0f
        val storage = leave {
            press(Key.DirectionDown)
            place = scrolled()
        }
        tvTest(WIDTH, uiState = UiStateKeeper(storage, "tv")) {
            assertEquals(place, scrolled(), "after a restart")
            press(Key.DirectionRight)
            assertEquals("More", focusedLabel())
            assertEquals(place, scrolled(), "with the next button")
            press(Key.Enter)
            waitUntil("the title is open", TIMEOUT_MS) { atTitle() }
            press(Key.DirectionUp)
            back()
            waitUntil("Back leads to the button", TIMEOUT_MS) { focusedLabel() == "More" }
            waitForIdle()
            assertEquals(place, scrolled(), "back from the title, where the last key was Up")
            press(Key.DirectionDown)
            press(Key.DirectionUp)
            assertEquals(0f, scrolled(), "up again")
        }
    }

    @Test
    fun `one Up leads Home to its top when it opens further down`() {
        val storage = leave { press(Key.DirectionDown) }
        tvTest(WIDTH, uiState = UiStateKeeper(storage, "tv")) { upLeadsToTop() }
    }

    @Test
    fun `one Up on Back leads a title's page to its top when it opens further down`() {
        addTitles("Film", 30, year = 2028)
        val storage = leave {
            pressUntil(Key.DirectionDown, "Your library")
            press(Key.DirectionDown)
            press(Key.Enter)
            waitUntil("the title is open", TIMEOUT_MS) { focusedLabel() == "Back" }
            repeat(3) { press(Key.DirectionDown) }
        }
        // The button that is just above what shows gets focus. Back lies over the page, which stays where it is until
        // nothing is above what has focus.
        tvTest(WIDTH, uiState = UiStateKeeper(storage, "tv"), at = "Trailer") {
            press(Key.DirectionUp)
            assertEquals("Back", focusedLabel())
            upLeadsToTop()
        }
    }

    @Test
    fun `Up still leads to what is above a title's button when its page opens further down`() {
        val storage = leave {
            openTitle()
            pressUntil(Key.DirectionDown) { it.startsWith("Second") }
        }
        tvTest(WIDTH, uiState = UiStateKeeper(storage, "tv")) {
            assertTrue(atTitle() && scrolled() > 0f, "opens on ${focusedLabel()} at ${scrolled()}")
            for (label in listOf("Trailer", "Back", "Back")) {
                pressOnce(Key.DirectionUp)
                assertEquals(label, focusedLabel())
                assertEquals(0f, scrolled(), "with $label")
            }
        }
    }

    /** From further down a page, whose topmost item has focus: Up shows its top, and does nothing after that. */
    private fun ComposeUiTest.upLeadsToTop() {
        val label = focusedLabel()
        assertTrue(scrolled() > 0f, "it opens where it was left")
        repeat(2) {
            pressOnce(Key.DirectionUp)
            assertEquals(0f, scrolled(), "the page's top")
            assertEquals(label, focusedLabel(), "nothing above it takes focus")
        }
    }

    /** What the app keeps when it is left where [way] leads, scrolled. */
    private fun leave(way: ComposeUiTest.() -> Unit): Storage {
        val storage = Storage()
        val keeper = UiStateKeeper(storage, "tv")
        tvTest(WIDTH, uiState = keeper) {
            way()
            assertTrue(scrolled() > 0f, "scrolled on ${focusedLabel()}")
            waitUntil("the page has noted its place", TIMEOUT_MS) {
                mainClock.advanceTimeByFrame()
                keeper.saveAndFreeze()
                storage.saved.isNotEmpty()
            }
        }
        return storage
    }

    /** Down to the end of the title's page and back up to [first], which it has at its top. */
    private fun ComposeUiTest.returnsToTop(first: Rect) {
        val label = focusedLabel()
        assertEquals(0f, topOf(TITLE_HERO_TAG))
        repeat(6) { press(Key.DirectionDown) }
        assertTrue(scrolled() > 0f, "down on ${focusedLabel()}")
        // The way up can lead to the button beside it.
        pressUntil(Key.DirectionUp) { it == label || focusedBounds()?.overlapsRow(first) == true }
        assertEquals(first.top, focusedBounds()?.top, "${focusedLabel()} is where it was at first")
        assertEquals(0f, topOf(TITLE_HERO_TAG), "and so is the picture over it")
    }

    private fun Rect.overlapsRow(other: Rect) = height == other.height && width <= other.width * 2

    private fun ComposeUiTest.topOf(tag: String): Float? =
        onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.positionInRoot?.y

    /** How far the page on top is scrolled. */
    private fun ComposeUiTest.scrolled(): Float =
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNodes()
            .first().config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke() ?: 0f

    /** Presses [key] and looks at the page in every frame after that: it moves at most once. */
    private fun ComposeUiTest.pressOnce(key: Key) {
        val places = mutableListOf(scrolled())
        mainClock.autoAdvance = false
        onAllNodes(isRoot()).onFirst().performKeyInput { keyDown(key) }
        repeat(FRAMES) {
            mainClock.advanceTimeByFrame()
            places += scrolled()
        }
        onAllNodes(isRoot()).onFirst().performKeyInput { keyUp(key) }
        mainClock.autoAdvance = true
        waitForIdle()
        places += scrolled()
        val moves = places.zipWithNext().count { (before, after) -> before != after }
        assertTrue(moves <= 1, "$key to ${focusedLabel()} moves the page $moves times: $places")
    }

    /** What an app saves of its place, for the next run. */
    private class Storage : UiStateStorage {
        val saved = mutableMapOf<String, String>()

        override fun read(key: String): String? = saved[key]

        override fun write(key: String, value: String, sequence: Long) {
            saved[key] = value
        }
    }

    private companion object {
        const val FRAMES = 12
    }
}
