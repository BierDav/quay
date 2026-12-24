package quay.ui.shared

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import quay.ui.shared.tv.FocusRing
import quay.ui.shared.tv.TvFocusHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How often the remote's ring asks a TV for a frame: each is one it may have to draw whole. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvFocusRingTest {
    @Test
    fun `a page's ring asks for no frame while a menu over it has focus`() = runTest {
        val page = TvFocusHost()
        val frames = follow(page)
        advanceTimeBy(5_000)
        assertTrue(frames.asked > 0, "it looks now and then where focus is")

        page.menus(+1)
        advanceTimeBy(5_000)
        val before = frames.asked
        advanceTimeBy(60_000)
        assertEquals(before, frames.asked, "frames for a ring that doesn't show")

        page.menus(-1)
        advanceTimeBy(100)
        assertTrue(frames.asked > before, "it looks at once when the menu closes")
        val closed = frames.asked
        advanceTimeBy(5_000)
        assertTrue(frames.asked > closed + SETTLED, "and now and then after that")
    }

    @Test
    fun `an open menu leaves a slow TV pauses`() = runTest {
        val page = TvFocusHost()
        val ofPage = follow(page)
        page.menus(+1)
        // The worst case: the menu's ring wakes just as the page's has settled.
        advanceTimeBy(SETTLED * SLOW_FRAME_MS)
        val ofMenu = follow(TvFocusHost())
        advanceTimeBy(5_000)
        var busy = 0
        repeat(CHECKS) {
            advanceTimeBy(SLOW_FRAME_MS)
            if (ofPage.waiting || ofMenu.waiting) busy++
        }
        assertTrue(busy < CHECKS * 2 / 3, "a frame was asked for in $busy of $CHECKS")
    }

    private fun TestScope.follow(host: TvFocusHost): SlowFrames {
        val frames = SlowFrames(this)
        val ring = FocusRing(host)
        host.onOwnFocusChanged = { ring.wake(glide = false) }
        backgroundScope.launch(frames) { ring.follow() }
        return frames
    }

    private fun TvFocusHost.menus(more: Int) {
        ownFocus += more
        onOwnFocusChanged?.invoke()
    }

    /** The frames of a TV that takes [SLOW_FRAME_MS] to draw one. */
    private class SlowFrames(private val test: TestScope) : MonotonicFrameClock {
        var asked = 0
        var waiting = false

        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            asked++
            waiting = true
            delay(SLOW_FRAME_MS)
            waiting = false
            return onFrame(test.currentTime * 1_000_000)
        }
    }

    private companion object {
        const val SLOW_FRAME_MS = 100L
        const val SETTLED = 6
        const val CHECKS = 200
    }
}
