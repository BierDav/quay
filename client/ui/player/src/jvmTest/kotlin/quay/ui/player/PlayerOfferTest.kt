package quay.ui.player

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The button that skips what plays or goes on to the next episode: when it shows, and that it stands in the time's row
 * at the same spot whether the rest of the HUD shows or not.
 */
@OptIn(ExperimentalTestApi::class)
class PlayerOfferTest {
    private val bed = PlayerTestBed()

    @AfterTest
    fun tearDown() = bed.close()

    @Test
    fun `an intro's skip shows on its own as the intro starts, and with the HUD after that`() = player {
        bed.skip("intro", INTRO_MS, INTRO_MS + 90_000)
        val fake = bed.show(this, atMs = INTRO_MS - 2_000)
        bed.play(this, fake, 1_000)
        assertEquals(null, place(SKIP_TAG), "nothing to skip before the intro")

        bed.play(this, fake, 4_000)
        assertTrue(!shows("Pause"), "the HUD is hidden")
        val alone = assertNotNull(place(SKIP_TAG), "the intro starts with the button")
        bed.capture(this, "desktop-skip-intro-alone")

        bed.play(this, fake, OFFER_MS)
        assertEquals(null, place(SKIP_TAG), "it goes after a while")

        tapVideo()
        assertTrue(shows("Pause"), "a tap brings up the HUD")
        assertEquals(alone, place(SKIP_TAG), "with the button exactly where it stood without it")
        assertInTheTimesRow(alone)
        bed.capture(this, "desktop-skip-intro-hud")

        onNodeWithTag(SKIP_TAG).performClick()
        bed.play(this, fake, 300)
        assertEquals(INTRO_MS + 90_000, fake.shown.seeks.last(), "it skips to the intro's end")
        assertEquals(null, place(SKIP_TAG), "and is gone there")
    }

    @Test
    fun `resumed in the middle of an intro, its skip waits for the HUD`() = player {
        bed.skip("intro", INTRO_MS, INTRO_MS + 90_000)
        val fake = bed.show(this, atMs = INTRO_MS + 30_000)
        bed.play(this, fake, 1_000)
        assertEquals(null, place(SKIP_TAG))
        tapVideo()
        assertNotNull(place(SKIP_TAG))
    }

    @Test
    fun `the button does not move while the HUD comes up under it`() = player {
        bed.skip("recap", INTRO_MS, INTRO_MS + 60_000)
        val fake = bed.show(this, atMs = INTRO_MS - 1_000)
        bed.play(this, fake, 5_000)
        val alone = assertNotNull(place(SKIP_TAG))
        onAllNodesWithText("Skip recap").fetchSemanticsNodes().single()
        onRoot().performTouchInput { click(center) }
        repeat(60) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertEquals(alone, place(SKIP_TAG), "frame $it of the HUD coming up")
        }
        assertTrue(shows("Pause"), "the tap brought up the HUD")
    }

    @Test
    fun `without autoplay the next episode shows on its own as the credits start, and with the HUD after that`() =
        player {
            bed.settings(autoplay = false)
            bed.skip("outro", OUTRO_MS, PlayerTestBed.DURATION_MS)
            val fake = bed.show(this, atMs = OUTRO_MS - 2_000)
            bed.play(this, fake, 5_000)
            val alone = assertNotNull(place(NEXT_EPISODE_TAG))
            assertTrue(onAllNodesWithText("Watch credits").fetchSemanticsNodes().isEmpty())
            bed.capture(this, "desktop-next-episode-alone")

            bed.play(this, fake, OFFER_MS)
            assertEquals(null, place(NEXT_EPISODE_TAG), "the credits play on without it")

            tapVideo()
            assertEquals(alone, place(NEXT_EPISODE_TAG))
            assertInTheTimesRow(alone)
            bed.capture(this, "desktop-next-episode-hud")
            onNodeWithTag(NEXT_EPISODE_TAG).performClick()
            bed.play(this, fake, 100)
            assertEquals("video-2", bed.advanced?.videoId)
        }

    @Test
    fun `credits with something after them can be skipped when no episode follows`() = player {
        bed.skip("outro", OUTRO_MS, OUTRO_MS + 60_000)
        // Watched to the last episode there is.
        bed.withoutNextEpisode()
        val fake = bed.show(this, atMs = OUTRO_MS - 1_000)
        bed.play(this, fake, 3_000)
        onNodeWithTag(SKIP_TAG).performClick()
        bed.play(this, fake, 300)
        assertEquals(OUTRO_MS + 60_000, fake.shown.seeks.last())
    }

    @Test
    fun `on a TV, Down goes to the button from the video at any time during the intro`() = player(tv = true) {
        bed.skip("intro", INTRO_MS, INTRO_MS + 90_000)
        val fake = bed.show(this, atMs = INTRO_MS - 1_000, tv = true)
        bed.play(this, fake, OFFER_MS + 4_000)
        assertEquals(null, place(SKIP_TAG))
        press(Key.DirectionDown)
        bed.play(this, fake, 300)
        assertEquals("Skip intro", focusedLabel())
        bed.capture(this, "tv-skip-intro")
        press(Key.Enter)
        bed.play(this, fake, 300)
        assertEquals(INTRO_MS + 90_000, fake.shown.seeks.last())
    }

    private fun DesktopComposeUiTest.place(tag: String): Rect? = tagged(tag).firstOrNull()?.boundsInRoot

    /** The [button] and the time are the row's two ends: as high as one another, and as far from the edges. */
    private fun DesktopComposeUiTest.assertInTheTimesRow(button: Rect) {
        val time = onAllNodesWithText("45:00", substring = true).fetchSemanticsNodes().single().boundsInRoot
        assertEquals(time.top, button.top)
        assertEquals(time.bottom, button.bottom)
        assertEquals(time.left, WIDTH - button.right)
    }

    private fun player(tv: Boolean = false, test: suspend DesktopComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(if (tv) 960 else WIDTH, if (tv) 540 else 640, testTimeout = 6.minutes, block = test)

    private companion object {
        const val WIDTH = 1138
        const val INTRO_MS = 60_000L
        const val OUTRO_MS = 43 * 60_000L
    }
}
