package quay.ui.shared.screens

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EpisodeReleaseTest {
    private val today = LocalDate(2026, 12, 21)

    @Test
    fun onlyFutureEpisodesWithoutVideoAreAnnounced() {
        assertEquals(LocalDate(2026, 12, 23), announcedDate("2026-12-23", false, today))
        assertNull(announcedDate("2026-12-23", true, today))
        assertNull(announcedDate("2026-12-21", false, today))
        assertNull(announcedDate("2026-12-20", false, today))
    }

    @Test
    fun absentAndInvalidDatesLeaveTheEpisodeUnavailable() {
        assertNull(announcedDate(null, false, today))
        assertNull(announcedDate("", false, today))
        assertNull(announcedDate("2027-02-29", false, today))
    }
}
