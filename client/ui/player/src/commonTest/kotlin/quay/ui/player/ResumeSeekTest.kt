package quay.ui.player

import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResumeSeekTest {
    /** A player whose first [dropped] seeks are lost, as AVPlayer loses those that come before the item is ready. */
    private class FakePlayer(private val dropped: Int) {
        val position = mutableLongStateOf(0L)
        var seeks = 0

        fun seek(to: Long) {
            if (seeks++ < dropped) return
            position.longValue = to
            Snapshot.sendApplyNotifications()
        }
    }

    @Test
    fun aDroppedSeekLeavesItAtZeroWhichIsNotWhereItResumes() {
        assertFalse(resumeLanded(position = 0L, start = 1_500L), "0 is no landing, even within the slack")
        assertFalse(resumeLanded(position = 0L, start = 754_000L))
        assertTrue(resumeLanded(position = 1_000L, start = 1_500L))
        assertTrue(resumeLanded(position = 754_000L - RESUME_SLACK_MS, start = 754_000L))
        assertFalse(resumeLanded(position = 754_000L - RESUME_SLACK_MS - 1, start = 754_000L))
    }

    @Test
    fun seeksAgainUntilOneLands() = runTest {
        val player = FakePlayer(dropped = 2)
        val landed =
            seekUntilLanded(754_000L, waitMs = 10_000L, seek = player::seek, position = player.position::longValue)
        assertTrue(landed)
        assertEquals(3, player.seeks)
        assertEquals(754_000L, player.position.longValue)
    }

    @Test
    fun everySeekDroppedGivesUpWithoutLanding() = runTest {
        val player = FakePlayer(dropped = Int.MAX_VALUE)
        val landed =
            seekUntilLanded(1_500L, waitMs = 10_000L, seek = player::seek, position = player.position::longValue)
        // The caller then opens it paused and keeps the saved position rather than play on from 0.
        assertFalse(landed)
        assertEquals(10_000L, currentTime)
        assertEquals(0L, player.position.longValue)
        assertTrue(player.seeks > 1, "it seeks again while it waits")
    }

    @Test
    fun aRetryAfterAMissedResumeOpensWhereItResumesNotWhereThePlayerStands() {
        // The seek never landed, so the player still stands where it opened.
        val missed = retryStart(loaded = true, resumeMissed = true, startingPosition = 754_000L, position = 0L)
        assertEquals(754_000L, missed)
        assertEquals(30_000L, retryStart(loaded = true, resumeMissed = false, startingPosition = 0, position = 30_000L))
        assertEquals(null, retryStart(loaded = false, resumeMissed = true, startingPosition = 754_000L, position = 0))
    }
}
