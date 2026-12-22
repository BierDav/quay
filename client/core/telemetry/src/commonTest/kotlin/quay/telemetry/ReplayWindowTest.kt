package quay.telemetry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ReplayWindowTest {
    private val window = ReplayWindow()

    @Test
    fun recordsWhileTheUserActsAndFiveSecondsAfter() {
        assertEquals(ReplayStep.START, window.interaction(0))
        assertEquals(ReplayStep.CONTINUE, window.interaction(4_000))
        assertEquals(1_000, window.remainingMs(8_000))
        assertNull(window.remainingMs(9_000))
    }

    @Test
    fun watchingAFilmRecordsNothingUntilTheNextTouch() {
        window.interaction(0)
        assertNull(window.remainingMs(5_000))
        assertNull(window.remainingMs(60_000))
        assertEquals(ReplayStep.RESUME, window.interaction(60_000))
        assertNotNull(window.remainingMs(61_000))
    }

    @Test
    fun aLongBreakStartsAReplayOfItsOwn() {
        window.interaction(0)
        window.remainingMs(5_000)
        assertEquals(ReplayStep.START, window.interaction(300_000))
        assertEquals(ReplayStep.CONTINUE, window.interaction(300_100))
    }

    @Test
    fun aReplayEndsBeforeSentryCutsItOff() {
        assertEquals(ReplayStep.START, window.interaction(0))
        for (minute in 1..54) assertEquals(ReplayStep.CONTINUE, window.interaction(minute * 60_000L))
        assertEquals(ReplayStep.START, window.interaction(55 * 60_000L))
    }

    @Test
    fun recordsNothingBeforeTheFirstInteraction() = assertNull(window.remainingMs(0))
}
