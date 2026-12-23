package quay.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.data.download.DownloadHttpException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackRecoveryTest {
    /**
     * A player on a stream that fails while [down]: each open is a try, which fails at once while the stream is down
     * and plays from where it was asked to otherwise. It never closes itself; [closes] counts if it tried.
     */
    private class FlakyPlayer(scope: TestScope) {
        var down = false

        /** A try opens and seeks to where it resumes, but plays only once [back] says so. */
        var holdBack = false
        var positionMs = 0L
        private var openedAtMs: Long? = null
        var playing = false
        val tries = mutableListOf<Pair<Long, Long?>>()
        var closes = 0
        val recovery = PlaybackRecovery(scope.backgroundScope, now = { scope.currentTime }) { resume ->
            tries += scope.currentTime to resume
            open(resume)
        }

        fun open(resume: Long?) {
            if (down) {
                recovery.fail(PlaybackFailure.OFFLINE)
                return
            }
            positionMs = resume ?: 0L
            openedAtMs = positionMs
            if (!holdBack) back()
        }

        /** The try that opened plays. */
        fun back() {
            playing = true
            recovery.recovered(openedAtMs) { positionMs = it }
        }

        /** The stream drops mid-play, where it stands. */
        fun drop() {
            down = true
            playing = false
            recovery.fail(PlaybackFailure.OFFLINE, positionMs)
        }
    }

    @Test
    fun `a failing stream is tried again with growing pauses, for ever, from where it stopped`() = runTest {
        val player = FlakyPlayer(this)
        player.positionMs = 1_234_000
        player.drop()
        assertEquals(PlaybackFailure.OFFLINE, player.recovery.failure)
        assertEquals(1_000L, player.recovery.nextRetryAtMs)

        // Ten minutes of a stream that stays down.
        advanceTimeBy(10 * 60_000L)
        runCurrent()
        val at = player.tries.map { it.first }
        assertEquals(listOf(1_000L, 3_000L, 7_000L, 15_000L, 30_000L, 45_000L), at.take(6))
        // Every 15 seconds from then on, for as long as the player is open.
        assertTrue(at.zipWithNext().drop(4).all { (a, b) -> b - a == 15_000L }, "every 15 s: $at")
        assertTrue(player.tries.size > 40, "never gave up: ${player.tries.size} tries")
        assertTrue(player.tries.all { it.second == 1_234_000L }, "each try resumes where it stopped")
        assertEquals(0, player.closes)
        assertEquals(PlaybackFailure.OFFLINE, player.recovery.failure)

        // The network comes back: the next try plays on from the same spot, and the error goes.
        player.down = false
        advanceTimeBy(15_001)
        assertTrue(player.playing)
        assertEquals(1_234_000L, player.positionMs)
        assertNull(player.recovery.failure)
        assertNull(player.recovery.nextRetryAtMs)
    }

    @Test
    fun `play tries again at once`() = runTest {
        val player = FlakyPlayer(this)
        player.positionMs = 60_000
        player.drop()
        advanceTimeBy(7_500)
        runCurrent()
        val before = player.tries.size
        assertEquals(15_000L, player.recovery.nextRetryAtMs, "waiting 8 s for the fourth try")

        player.down = false
        player.recovery.retryNow()
        assertEquals(before + 1, player.tries.size)
        assertTrue(player.playing)
        assertEquals(60_000L, player.positionMs)
        assertFalse(player.recovery.failing)
        // Nothing left waiting to open it again.
        advanceTimeBy(60_000)
        assertEquals(before + 1, player.tries.size)
    }

    @Test
    fun `a seek while it fails moves where the next try resumes`() = runTest {
        val player = FlakyPlayer(this)
        player.positionMs = 60_000
        player.drop()
        player.recovery.seekTo(90_000)
        player.down = false
        advanceTimeBy(1_001)
        assertEquals(90_000L, player.positionMs)
    }

    @Test
    fun `a seek after a try opened, before it plays, is where it plays from`() = runTest {
        val player = FlakyPlayer(this)
        player.positionMs = 60_000
        player.drop()
        player.down = false
        player.holdBack = true
        advanceTimeBy(1_001)
        assertEquals(60_000L, player.positionMs, "the try opened where it stopped")
        assertTrue(player.recovery.failing, "but doesn't play yet")

        player.recovery.seekTo(90_000)
        player.back()
        assertFalse(player.recovery.failing)
        assertEquals(90_000L, player.positionMs, "it plays from the newer seek, not where the try opened")
    }

    @Test
    fun `the pauses start short again only once the stream has played for a while`() = runTest {
        val player = FlakyPlayer(this)
        player.drop()
        advanceTimeBy(7_001)
        assertEquals(3, player.tries.size)
        player.down = false
        advanceTimeBy(8_001)
        assertTrue(player.playing)

        // It fails again at once: the pauses carry on growing.
        player.drop()
        assertEquals(currentTime + 15_000L, player.recovery.nextRetryAtMs)
        player.down = false
        advanceTimeBy(15_001)
        assertTrue(player.playing)

        // After it played for half a minute, a new failure is tried again after a second.
        advanceTimeBy(PlaybackRecovery.STABLE_MS + 1)
        player.drop()
        assertEquals(currentTime + 1_000L, player.recovery.nextRetryAtMs)
    }

    @Test
    fun `a failure before the stream ever opened starts afresh rather than at zero`() = runTest {
        val player = FlakyPlayer(this)
        player.down = true
        player.recovery.fail(PlaybackFailure.SERVER)
        advanceTimeBy(1_001)
        assertEquals(listOf<Pair<Long, Long?>>(1_000L to null), player.tries)
    }

    @Test
    fun `failures read as what went wrong`() {
        assertEquals(PlaybackFailure.EXPIRED, playbackFailureOf(DownloadHttpException(403)))
        assertEquals(PlaybackFailure.SERVER, playbackFailureOf(DownloadHttpException(502)))
        assertEquals(PlaybackFailure.STREAM, playbackFailureOf(DownloadHttpException(404)))
        assertEquals(PlaybackFailure.OFFLINE, playbackFailureOf(Exception("wrapped", UnknownHostError("quay"))))
        assertEquals(PlaybackFailure.SERVER, playbackFailureOf(Exception("Could not start playback.")))
        assertEquals(PlaybackFailure.STREAM, playbackFailureOf(IllegalStateException("decoder")))
        assertEquals(PlaybackFailure.UNSUPPORTED, playbackFailureOf(Exception("wrapped", UnsupportedVideoException())))
    }

    private class UnknownHostError(message: String) : Exception(message)
}
