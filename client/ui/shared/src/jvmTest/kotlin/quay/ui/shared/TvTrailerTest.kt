package quay.ui.shared

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performKeyInput
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The remote's way over a series to its trailer, at the size of a TV's screen: neither a key nor a page on its way in
 * may lead to the rail, whose Home is the nearest thing below a page's Back.
 */
@OptIn(ExperimentalTestApi::class)
class TvTrailerTest : TvAppTest() {
    @Test
    fun `Down from Back and Up from the episodes lead to the trailer`() = seriesTest {
        openTitle()
        val way = walk(Key.DirectionDown)
        assertTrue(way.any { it.startsWith("Season") } && way.any { it.startsWith("Noel") }, "to the reviews: $way")
        assertInPage(way)
        assertTrue(checkNotNull(focusedBounds()).height < PIXELS_HIGH / 2, "an item is last: ${focusedBounds()}")
        val wayUp = walk(Key.DirectionUp)
        assertEquals(listOf("Trailer", "Back"), wayUp.takeLast(2), "and back up to the top: $wayUp")
        assertInPage(wayUp)
        press(Key.DirectionDown)
        assertEquals("Trailer", focusedLabel())
        capture("tv-trailer")
        val trailer = checkNotNull(focusedBounds())
        assertTrue(trailer.top >= 0 && trailer.bottom <= PIXELS_HIGH, "whole in view: $trailer")
        press(Key.DirectionDown)
        assertEquals(watchBounds(), focusedBounds(), "and on to the watch button")
    }

    @Test
    fun `OK opens the trailer, and the remote is still on it afterwards`() = seriesTest {
        openTitle()
        press(Key.DirectionUp)
        val trailer = focusedBounds()
        assertEquals("Trailer", focusedLabel())
        press(Key.Enter)
        assertEquals(listOf("https://www.youtube.com/watch?v=TcMBFSGVi1c"), (platform as FakePlatform).opened)
        assertEquals(trailer, focusedBounds())
    }

    @Test
    fun `a page on its way in never shows the remote in the rail`() = seriesTest(motion = true) {
        for (frame in FRAMES) {
            assertInPage(track(frame) { key(Key.Enter) })
            assertTrue(atTitle(), "at $frame ms a frame the title opens on ${focusedLabel()}")
            assertInPage(track(frame) { remote.back() })
            assertEquals("More", focusedLabel(), "at $frame ms a frame Back leads to the button that opened it")
        }
    }

    @Test
    fun `a key pressed while a page is on its way in moves nothing`() = seriesTest(motion = true) {
        for (frame in FRAMES) {
            for (after in KEY_MS) {
                for (key in if (frame == FRAMES.first()) listOf(Key.DirectionDown) else Directions) {
                    val what = "$key $after ms after OK, at $frame ms a frame"
                    key(Key.Enter)
                    frames(maxOf(1, after / frame), frame)
                    key(key)
                    frames(SETTLE_MS / frame, frame)
                    assertTrue(atTitle(), "$what, leads to ${focusedLabel()}")
                    remote.back()
                    frames(SETTLE_MS / frame, frame)
                    assertEquals("More", focusedLabel(), "$what, then Back")
                }
            }
        }
    }

    /** The app on Home's "More" button, which opens a series with seasons, episodes, a trailer and reviews. */
    private fun seriesTest(motion: Boolean = false, body: ComposeUiTest.() -> Unit) {
        platform = FakePlatform(mockApi(reviews = { REVIEWS }))
        runBlocking {
            for (number in 2..3) {
                store.powerSync.execute(
                    "INSERT INTO seasons (id, title_id, number, name, overview, created_at, updated_at) " +
                        "VALUES ('season-$number', '$SHOW', $number, '{}', '{}', '$TS', '$TS')",
                )
            }
        }
        // The screen's own pixels only where nothing moves: drawing them takes most of a test's time.
        tvTest(WIDTH, density = if (motion) 1f else DENSITY, motion = motion) {
            if (motion) {
                // Home's picture never comes to rest, so the test moves the clock itself.
                mainClock.autoAdvance = false
                key(Key.DirectionRight)
                frames(SETTLE_MS / FRAMES.first(), FRAMES.first())
                assertEquals("More", focusedLabel())
            }
            body()
        }
    }

    /** What has focus after each press of [key], until it stays where it is. */
    private fun ComposeUiTest.walk(key: Key): List<String> {
        val way = mutableListOf<String>()
        var from = focusedBounds() to focusedLabel()
        repeat(MAX_KEYS) {
            press(key)
            val to = focusedBounds() to focusedLabel()
            if (to == from) return way
            from = to
            way += to.second
        }
        error("no end: $way")
    }

    /** What has focus in every frame, each [frame] ms long, from [start] until everything has come to rest. */
    private fun ComposeUiTest.track(frame: Int, start: () -> Unit): List<String> {
        start()
        return List(SETTLE_MS / frame) {
            frames(1, frame)
            focusedLabel()
        }
    }

    private fun ComposeUiTest.key(key: Key) = onAllNodes(isRoot()).onFirst().performKeyInput {
        keyDown(key)
        keyUp(key)
    }

    private fun ComposeUiTest.frames(count: Int, frame: Int) = repeat(count) { mainClock.advanceTimeBy(frame.toLong()) }

    private fun assertInPage(way: List<String>) = assertTrue(way.none { it in Rail }, "leads to the rail: $way")

    private companion object {
        /** A TV's 1080 lines at the width Quay lays itself out for. */
        const val DENSITY = 1.5f
        const val PIXELS_HIGH = 1080f

        /** How long a frame takes, in milliseconds: at 60 Hz, and where a TV's web engine is at its slowest. */
        val FRAMES = listOf(16, 112)

        val Directions = listOf(Key.DirectionDown, Key.DirectionUp, Key.DirectionLeft)

        /** When a key comes after the OK that opens a page: while it slides in, and just before it comes to rest. */
        val KEY_MS = listOf(0, 200, 480)

        /** Longer than a page takes to come to rest with focus on it. */
        const val SETTLE_MS = 1_200

        val REVIEWS = listOf("Noel", "Robin", "Ivy").joinToString(prefix = """{"items":[""", postfix = "]}") {
            """{"id":"$it","author":"$it","createdAt":"2025-01-01T12:00:00Z","spoilers":false,"rating":7,""" +
                """"text":"Better than the last season.","url":"https://www.themoviedb.org/review/$it"}"""
        }
    }
}
