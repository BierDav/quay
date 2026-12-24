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
        val storage = Storage()
        var place = 0f
        val last = UiStateKeeper(storage, "tv")
        tvTest(WIDTH, uiState = last) {
            press(Key.DirectionDown)
            place = scrolled()
            assertTrue(place > 0f)
            waitUntil("the page has noted its place", TIMEOUT_MS) {
                mainClock.advanceTimeByFrame()
                last.saveAndFreeze()
                storage.saved.isNotEmpty()
            }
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
