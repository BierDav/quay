package quay.ui.shared.tv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TvSeekTest {
    @Test
    fun stepIsAHundredthOfTheVideoBetweenFiveSecondsAndAMinute() {
        assertEquals(5_000L, tvSeekStep(durationMs = 60_000L, run = 0))
        assertEquals(24_000L, tvSeekStep(durationMs = 40 * 60_000L, run = 0))
        assertEquals(60_000L, tvSeekStep(durationMs = 3 * 60 * 60_000L, run = 0))
    }

    @Test
    fun aHeldKeyStepsFurtherUpToFourTimes() {
        val duration = 40 * 60_000L
        assertEquals(24_000L, tvSeekStep(duration, run = 4))
        assertEquals(48_000L, tvSeekStep(duration, run = 5))
        assertEquals(96_000L, tvSeekStep(duration, run = 15))
        assertEquals(96_000L, tvSeekStep(duration, run = 50))
    }

    @Test
    fun theVideoFollowsOnlyOnCommit() {
        var position = 60_000L
        val seeks = mutableListOf<Long>()
        val seek = TvSeek({ position }, { 40 * 60_000L }, { seeks += it })

        seek.step(forward = true, now = 0)
        seek.step(forward = true, now = 1_000)
        seek.step(forward = false, now = 2_000)
        assertEquals(84_000L, seek.pendingMs)
        assertEquals(emptyList(), seeks)

        seek.commit()
        assertEquals(listOf(84_000L), seeks)
        assertNull(seek.pendingMs)

        position = 90_000L
        seek.step(forward = false, now = 10_000)
        assertEquals(66_000L, seek.pendingMs)
    }

    @Test
    fun theThumbStaysWithinTheVideo() {
        val seek = TvSeek({ 3_000L }, { 60_000L }, {})
        seek.step(forward = false, now = 0)
        assertEquals(0L, seek.pendingMs)
    }

    @Test
    fun aPressAtEitherEndStillCountsSoTheVideoWaitsForTheRemoteToRest() {
        val seek = TvSeek({ 3_000L }, { 60_000L }, {})
        seek.step(forward = false, now = 0)
        val before = seek.presses
        seek.step(forward = false, now = 100)
        assertEquals(0L, seek.pendingMs)
        assertEquals(before + 1, seek.presses)
    }

    @Test
    fun nothingMovesWhileTheLengthIsUnknown() {
        val seek = TvSeek({ 0L }, { 0L }, {})
        seek.step(forward = true, now = 0)
        assertNull(seek.pendingMs)
    }
}
