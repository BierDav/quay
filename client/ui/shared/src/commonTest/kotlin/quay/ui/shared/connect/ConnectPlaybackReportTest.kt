package quay.ui.shared.connect

import quay.player.playbackStatus
import quay.ui.shared.PlaybackRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectPlaybackReportTest {
    private val request = PlaybackRequest(
        titleId = "0195a000-0000-7000-8000-000000000001",
        episodeId = null,
        videoId = "0195a000-0000-7000-8000-000000000002",
        title = "Arrival",
        subtitle = null,
    )

    private fun report(buffering: Boolean = false, playWhenReady: Boolean = true, opening: Boolean = false) =
        request.toConnectPlayback(
            playbackStatus(
                opening = opening,
                failed = false,
                ended = false,
                buffering = buffering,
                playWhenReady = playWhenReady,
                positionMs = 61_500,
                durationMs = 6_960_000,
            ),
        )!!

    @Test
    fun `a player that stalls while play is wanted reports paused where it stands`() {
        val stalled = report(buffering = true)
        assertTrue(stalled.paused)
        assertEquals(61.5, stalled.positionSeconds)
        assertEquals(6960.0, stalled.durationSeconds)
    }

    @Test
    fun `a player still opening its stream reports paused`() {
        assertTrue(report(opening = true).paused)
    }

    @Test
    fun `a playing player reports playing`() {
        assertFalse(report().paused)
    }

    @Test
    fun `a paused player reports paused`() {
        assertTrue(report(playWhenReady = false).paused)
    }

    @Test
    fun `trailers are not reported`() {
        val trailer = request.copy(trailer = true)
        assertNull(trailer.toConnectPlayback(playbackStatus(false, false, false, false, true, 0, 0)))
    }
}
