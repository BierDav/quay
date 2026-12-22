package quay.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class PlaybackMeterTest {
    private val clock = TestTimeSource()
    private val waits = mutableListOf<PlaybackWait>()
    private var position = 0L
    private val meter = PlaybackMeter(clock, positionMs = { position }) { waits += it }

    @Test
    fun timesFromOpeningToTheFirstPicture() {
        show(PlaybackPhase.LOADING, shown = false)
        clock += 400.milliseconds
        meter.linked()
        clock += 3.seconds
        // Playing without a picture yet is still the cover.
        show(PlaybackPhase.PLAYING, shown = false)
        clock += 100.milliseconds
        show(PlaybackPhase.PLAYING)
        val startup = PlaybackWait.Startup(3_500.milliseconds, WaitOutcome.PLAYED, 0, link = 400.milliseconds)
        assertEquals(listOf<PlaybackWait>(startup), waits)
        assertTrue(startup.slow)
    }

    @Test
    fun aStreamGivenUpOnCountsAsAStart() {
        show(PlaybackPhase.LOADING, shown = false)
        clock += 8.seconds
        show(PlaybackPhase.FAILED, shown = false)
        clock += 1.seconds
        meter.close()
        meter.close()
        assertEquals(listOf<PlaybackWait>(PlaybackWait.Startup(9.seconds, WaitOutcome.LEFT, 1, link = null)), waits)
    }

    @Test
    fun aStallIsTimedWhereItHappened() {
        started()
        position = 65_000
        show(PlaybackPhase.LOADING)
        clock += 2.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(stall(2_000, StallCause.REBUFFER, position = 65_000), waits.single())
        assertTrue(waits.single().slow)
    }

    @Test
    fun aStallThatFailsAndComesBackIsOneStall() {
        started()
        show(PlaybackPhase.LOADING)
        clock += 15.seconds
        show(PlaybackPhase.FAILED)
        clock += 2.seconds
        show(PlaybackPhase.LOADING)
        clock += 1.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(stall(18_000, StallCause.REBUFFER, failures = 1), waits.single())
    }

    @Test
    fun waitingAfterASeekIsTheSeeks() {
        started()
        meter.asked(StallCause.SEEK)
        clock += 100.milliseconds
        show(PlaybackPhase.LOADING)
        clock += 2.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(stall(2_000, StallCause.SEEK), waits.single())
        assertFalse(waits.single().slow)

        // The next one, minutes later, is the stream's again.
        clock += 60.seconds
        show(PlaybackPhase.LOADING)
        clock += 1.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(StallCause.REBUFFER, (waits.last() as PlaybackWait.Stall).cause)
    }

    @Test
    fun aSeekThatNeededNoWaitExcusesNoLaterStall() {
        started()
        meter.asked(StallCause.SEEK)
        clock += 10.seconds
        show(PlaybackPhase.LOADING)
        clock += 1.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(StallCause.REBUFFER, (waits.single() as PlaybackWait.Stall).cause)
    }

    @Test
    fun theEndOfAVideoStillUploadingIsNoFault() {
        started()
        meter.update(PlaybackReading(PlaybackPhase.LOADING, wanted = true, shown = true, atLiveEdge = true))
        clock += 20.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(stall(20_000, StallCause.LIVE_EDGE), waits.single())
        assertFalse(waits.single().slow)
    }

    @Test
    fun flickersAndPausesAreNoStalls() {
        started()
        show(PlaybackPhase.LOADING)
        clock += 200.milliseconds
        show(PlaybackPhase.PLAYING)
        show(PlaybackPhase.PAUSED, wanted = false)
        clock += 60.seconds
        show(PlaybackPhase.PLAYING)
        assertEquals(emptyList(), waits)
    }

    @Test
    fun pausingAndClosingEndAStall() {
        started()
        show(PlaybackPhase.LOADING)
        clock += 3.seconds
        show(PlaybackPhase.LOADING, wanted = false)
        clock += 60.seconds
        show(PlaybackPhase.LOADING)
        clock += 4.seconds
        meter.close()
        assertEquals(
            listOf<PlaybackWait>(
                stall(3_000, StallCause.REBUFFER, WaitOutcome.PAUSED),
                stall(4_000, StallCause.REBUFFER, WaitOutcome.LEFT),
            ),
            waits,
        )
    }

    private fun started() {
        show(PlaybackPhase.PLAYING)
        waits.clear()
    }

    private fun show(phase: PlaybackPhase, wanted: Boolean = true, shown: Boolean = true) =
        meter.update(PlaybackReading(phase, wanted, shown))

    private fun stall(
        ms: Long,
        cause: StallCause,
        outcome: WaitOutcome = WaitOutcome.PLAYED,
        failures: Int = 0,
        position: Long = 0,
    ) = PlaybackWait.Stall(ms.milliseconds, outcome, failures, cause, position)
}
