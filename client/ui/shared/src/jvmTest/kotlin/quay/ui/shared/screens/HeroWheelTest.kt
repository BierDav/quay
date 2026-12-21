package quay.ui.shared.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTrackpadInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import quay.api.generated.models.HeroItemDTO
import quay.ui.shared.FakePlatform
import quay.ui.shared.mockApi
import quay.ui.theme.QuayTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A mouse wheel or touchpad turned sideways over the home hero turns it one page at a time, as its arrows do, and
 * turned up or down scrolls the page around it.
 */
@OptIn(ExperimentalTestApi::class)
class HeroWheelTest {
    @Test
    fun `one sideways notch turns one page, either way`() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        val pager = setHero()
        val start = pager.currentPage

        notch(1f)
        settle()
        assertEquals(start + 1, pager.settledPage, "a notch to the right turns to the next page")
        assertEquals(0f, pager.currentPageOffsetFraction, "and rests on it")

        notch(-1f)
        settle()
        assertEquals(start, pager.settledPage, "a notch to the left turns back")
    }

    @Test
    fun `a burst of notches turns one page, not one per notch`() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        val pager = setHero()
        val start = pager.currentPage

        repeat(BURST) {
            notch(1f)
            mainClock.advanceTimeBy(NOTCH_GAP_MS)
        }
        settle()
        assertEquals(start + 1, pager.settledPage, "the spun wheel turned one page")

        // The next notch after the page settled turns one more.
        notch(1f)
        settle()
        assertEquals(start + 2, pager.settledPage, "a later notch turns the next")
    }

    @Test
    fun `a touchpad swipe turns one page however far it runs`() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        val pager = setHero()
        val start = pager.currentPage

        // A touchpad's swipe and momentum: many fine deltas a frame apart, far more than a page wide in all.
        repeat(SWIPE_EVENTS) {
            notch(SWIPE_DELTA)
            mainClock.advanceTimeBy(FRAME_MS)
        }
        settle()
        assertEquals(start + 1, pager.settledPage, "one swipe, one page")
        assertEquals(0f, pager.currentPageOffsetFraction)
    }

    @Test
    fun `fingers lifting early in the turn leave it to finish`() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        val pager = setHero()
        val start = pager.currentPage

        // A short sideways pan whose fingers lift right after it turned the page, the turn still under way.
        onNodeWithTag(HOME_HERO_TAG).performTrackpadInput {
            panStart()
            repeat(PAN_MOVES) { panMoveBy(Offset(PAN_STEP, 0f)) }
            panEnd()
        }
        mainClock.advanceTimeBy(FRAME_MS * 2)
        assertTrue(pager.isScrollInProgress, "the page is still turning")
        settle()
        assertEquals(start + 1, pager.settledPage, "the turn finished on the next page")
        assertEquals(0f, pager.currentPageOffsetFraction)
    }

    @Test
    fun `a pan held through a pause turns no second page`() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        val pager = setHero()
        val start = pager.currentPage

        onNodeWithTag(HOME_HERO_TAG).performTrackpadInput {
            panStart()
            repeat(PAN_MOVES) { panMoveBy(Offset(PAN_STEP, 0f)) }
        }
        // The fingers rest until the turn has settled, then swipe on before lifting. The injected events keep a
        // clock of their own: the pause goes into it as well.
        settle()
        onNodeWithTag(HOME_HERO_TAG).performTrackpadInput {
            panMoveBy(Offset(PAN_STEP, 0f), delayMillis = SETTLE_MS)
            repeat(PAN_MOVES) { panMoveBy(Offset(PAN_STEP, 0f)) }
        }
        settle()
        assertEquals(start + 1, pager.settledPage, "one pan, one page")
        onNodeWithTag(HOME_HERO_TAG).performTrackpadInput { panEnd() }
        settle()
        assertEquals(start + 1, pager.settledPage, "and lifting the fingers keeps it")
    }

    @Test
    fun `the wheel turned down scrolls the page and leaves the hero`() = runDesktopComposeUiTest(WIDTH, HEIGHT) {
        lateinit var scroll: ScrollState
        val pager = setHero { hero ->
            scroll = rememberScrollState()
            Column(Modifier.verticalScroll(scroll)) {
                hero()
                Spacer(Modifier.height(1_000.dp))
            }
        }
        val start = pager.currentPage

        onNodeWithTag(HOME_HERO_TAG).performMouseInput { scroll(2f, ScrollWheel.Vertical) }
        settle()
        assertTrue(scroll.value > 0, "the page scrolled down over the hero")
        assertEquals(start, pager.settledPage, "the hero stayed on its page")
    }

    private fun ComposeUiTest.notch(delta: Float) =
        onNodeWithTag(HOME_HERO_TAG).performMouseInput { scroll(delta, ScrollWheel.Horizontal) }

    /** Runs the clock past a page turn's animation, but not as far as the hero's own turn after 9s. */
    private fun ComposeUiTest.settle() = mainClock.advanceTimeBy(SETTLE_MS)

    private fun ComposeUiTest.setHero(
        around: @androidx.compose.runtime.Composable (hero: @androidx.compose.runtime.Composable () -> Unit) -> Unit =
            { it() },
    ): PagerState {
        mainClock.autoAdvance = false
        val items = (1..3).map(::heroItem)
        val pager = PagerState(currentPage = items.size * 1_000) { items.size * 2_000 }
        val platform = FakePlatform(mockApi())
        setContent {
            QuayTheme {
                Surface {
                    around {
                        HeroPager(
                            items = items,
                            pagerState = pager,
                            heroVisible = true,
                            wideLayout = true,
                            height = 400.dp,
                            horizontalPadding = 48.dp,
                            platform = platform,
                            store = null,
                            onOpenDetails = {},
                            onPlayPreviewTitle = {},
                        )
                    }
                }
            }
        }
        mainClock.advanceTimeBy(FRAME_MS)
        return pager
    }

    private fun heroItem(n: Int) = HeroItemDTO(
        genres = emptyList(),
        kind = HeroItemDTO.Kind.MOVIE,
        name = "Title $n",
        originalTitle = "Title $n",
        overview = "",
        previewStartSeconds = 0.0,
        tmdbId = n,
        voteAverage = 0.0,
    )

    private companion object {
        const val WIDTH = 1_000
        const val HEIGHT = 600
        const val FRAME_MS = 16L
        const val SETTLE_MS = 2_000L
        const val BURST = 6
        const val NOTCH_GAP_MS = 40L
        const val SWIPE_EVENTS = 60
        const val SWIPE_DELTA = 0.4f
        const val PAN_MOVES = 4
        const val PAN_STEP = 12f
    }
}
