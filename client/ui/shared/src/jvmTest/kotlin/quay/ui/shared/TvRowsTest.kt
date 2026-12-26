package quay.ui.shared

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where a row of Home stands on a TV: newer titles don't hide at its start, and it keeps the remote's place. */
@OptIn(ExperimentalTestApi::class)
class TvRowsTest : TvAppTest() {
    @Test
    fun `a row at its start stays there when newer titles come in`() = tvTest(WIDTH) {
        val left = checkNotNull(
            run {
                press(Key.DirectionDown)
                focusedBounds()
            },
        ).left
        pressUntil(Key.DirectionDown, "Your library")
        press(Key.DirectionUp)
        addTitles("New", 12, year = 2030)
        waitUntil("the newest title is there", TIMEOUT_MS) { shows("New 12") || shows("New 1") }
        waitForIdle()
        capture("tv-row-newer")
        assertEquals(left, boundsOf("New 12")?.left, "the newest title is the row's first")
        // With the remote in the row, the card it is on is what has to stay in sight.
        pressUntil(Key.DirectionDown, "New 12, 2025")
        addTitles("Newer", 12, year = 2031)
        waitUntil("they are there", TIMEOUT_MS) { boundsOf("New 12")?.left?.let { it >= left } == true }
        waitForIdle()
        assertEquals("New 12, 2025", focusedLabel())
        val card = checkNotNull(focusedBounds())
        assertTrue(card.left >= left && card.right <= WIDTH, "it is in sight: $card")
        assertTrue(boundsOf("Newer 12")?.isEmpty != false, "the newer ones are before it, out of sight")
    }

    @Test
    fun `a row keeps its place while it is out of sight`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            toLibrary()
            repeat(12) { press(Key.DirectionRight) }
            assertEquals("Film 18, 2025", focusedLabel())
            val place = focusedBounds()
            repeat(7) { press(Key.DirectionDown) }
            assertNull(boundsOf("Film 18"), "the row is gone, not only out of sight")
            pressUntil(Key.DirectionUp, "Your library")
            assertEquals(place?.left, boundsOf("Film 18")?.left, "it is where it was")
        }
    }

    @Test
    fun `Back returns to the card that was opened when newer titles have come in`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            toLibrary()
            press(Key.Enter)
            waitUntil("the title is open", TIMEOUT_MS) { focusedLabel() !in setOf("", "Film 30, 2025") }
            waitForIdle()
            addNewer()
            back()
            waitUntil("Back leads to the card", TIMEOUT_MS) { focusedLabel() == "Film 30, 2025" }
        }
    }

    @Test
    fun `a row shows newer titles once the remote has left it for its name`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            toLibrary()
            val left = focusedBounds()?.left
            press(Key.DirectionUp)
            assertEquals("Your library", focusedLabel())
            addNewer()
            assertEquals(left, boundsOf("Newer 12")?.left, "the newest title is the row's first")
            assertEquals("Your library", focusedLabel())
        }
    }

    @Test
    fun `the remote returns to a row's name, also when newer titles have come in`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            toLibrary()
            press(Key.DirectionUp)
            press(Key.Enter)
            waitUntil("the row's own page is open", TIMEOUT_MS) { focusedLabel() != "Your library" }
            waitForIdle()
            back()
            waitUntil("Back leads to the name", TIMEOUT_MS) { focusedLabel() == "Your library" }
            addNewer()
            press(Key.DirectionLeft)
            assertTrue(focusedLabel() in Rail, focusedLabel())
            press(Key.DirectionRight)
            assertEquals("Your library", focusedLabel(), "Right from the rail")
            press(Key.Enter)
            waitUntil("the row's own page is open again", TIMEOUT_MS) { focusedLabel() != "Your library" }
            waitForIdle()
            back()
            waitUntil("Back leads to the name again", TIMEOUT_MS) { focusedLabel() == "Your library" }
        }
    }

    @Test
    fun `Right from the rail returns to the card when newer titles have come in`() {
        addTitles("Film", 30, year = 2028)
        tvTest(WIDTH) {
            toLibrary()
            press(Key.DirectionLeft)
            assertTrue(focusedLabel() in Rail, focusedLabel())
            addNewer()
            press(Key.DirectionRight)
            assertEquals("Film 30, 2025", focusedLabel())
        }
    }

    /** To the first card of the library's row. */
    private fun ComposeUiTest.toLibrary() {
        pressUntil(Key.DirectionDown, "Your library")
        press(Key.DirectionDown)
        assertEquals("Film 30, 2025", focusedLabel())
    }

    /** Newer titles, and time for them to be on the page, which can be under another one. */
    private fun ComposeUiTest.addNewer() {
        addTitles("Newer", 12, year = 2031)
        waitUntil("they are there", TIMEOUT_MS) { NEWER.any { shows(it) } }
        waitForIdle()
    }

    private companion object {
        /** Those that the row composes, wherever it stands, are some of these. */
        val NEWER = (1..12).map { "Newer $it" }
    }
}
