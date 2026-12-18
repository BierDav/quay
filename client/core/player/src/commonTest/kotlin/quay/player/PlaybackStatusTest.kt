package quay.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackStatusTest {
    private fun status(
        opening: Boolean = false,
        failed: Boolean = false,
        ended: Boolean = false,
        buffering: Boolean = false,
        playWhenReady: Boolean = true,
        suppressed: Boolean = false,
    ) = playbackStatus(opening, failed, ended, buffering, playWhenReady, 42_000, 90_000, suppressed)

    @Test
    fun `buffering while play is wanted shows as loading, not playing`() {
        val stalled = status(buffering = true)
        assertEquals(PlaybackPhase.LOADING, stalled.phase)
        assertTrue(stalled.loading)
        // Now Playing, picture in picture and Connect see it paused, so no clock runs ahead of the picture...
        assertFalse(stalled.playing)
        // ...while the button still offers pause: it resumes on its own once media arrives.
        assertTrue(stalled.showsPause)
    }

    @Test
    fun `opening the stream shows as loading`() {
        val opening = status(opening = true, playWhenReady = false)
        assertEquals(PlaybackPhase.LOADING, opening.phase)
        assertFalse(opening.playing)
    }

    @Test
    fun `ready and wanted plays`() {
        val playing = status()
        assertEquals(PlaybackPhase.PLAYING, playing.phase)
        assertTrue(playing.playing)
        assertFalse(playing.loading)
        assertTrue(playing.showsPause)
    }

    @Test
    fun `ready and not wanted is paused`() {
        val paused = status(playWhenReady = false)
        assertEquals(PlaybackPhase.PAUSED, paused.phase)
        assertFalse(paused.playing)
        assertFalse(paused.showsPause)
    }

    @Test
    fun `buffering while paused after a seek still shows as loading`() {
        val seeking = status(buffering = true, playWhenReady = false)
        assertEquals(PlaybackPhase.LOADING, seeking.phase)
        assertFalse(seeking.playing)
        assertFalse(seeking.showsPause)
    }

    @Test
    fun `held by the platform is paused but still wanted`() {
        val held = status(suppressed = true)
        assertEquals(PlaybackPhase.PAUSED, held.phase)
        assertFalse(held.playing)
        assertTrue(held.showsPause)
    }

    @Test
    fun `the end offers play again`() {
        val ended = status(ended = true)
        assertEquals(PlaybackPhase.ENDED, ended.phase)
        assertFalse(ended.playing)
        assertFalse(ended.showsPause)
    }

    @Test
    fun `an error wins over everything else`() {
        val failed = status(failed = true, opening = true, buffering = true)
        assertEquals(PlaybackPhase.FAILED, failed.phase)
        assertFalse(failed.playing)
        assertFalse(failed.loading)
        // It still wants to play, and does once the stream is back.
        assertTrue(failed.showsPause)
        assertEquals(PlayAction.NONE, failed.onPlay)
        assertFalse(status(failed = true, playWhenReady = false).showsPause)
    }

    @Test
    fun `unknown positions read as zero`() {
        val unknown = playbackStatus(false, false, false, false, true, positionMs = -1, durationMs = -9)
        assertEquals(0, unknown.positionMs)
        assertEquals(0, unknown.durationMs)
    }

    @Test
    fun `a pause while the stream opens offers play, and play wanted offers pause`() {
        // Android keeps the intent while it resolves the stream and applies it when preparing the item.
        assertTrue(status(opening = true, playWhenReady = true).showsPause)
        val pausedWhileOpening = status(opening = true, playWhenReady = false)
        assertEquals(PlaybackPhase.LOADING, pausedWhileOpening.phase)
        assertFalse(pausedWhileOpening.showsPause)
    }

    @Test
    fun `play is ignored while play is already wanted, even in the last moments`() {
        val nearTheEnd = playbackStatus(false, false, false, false, true, positionMs = 89_900, durationMs = 90_000)
        assertEquals(PlayAction.NONE, nearTheEnd.onPlay)
        assertEquals(PlayAction.NONE, status(buffering = true).onPlay)
        assertEquals(PlayAction.NONE, status(opening = true).onPlay)
    }

    @Test
    fun `play resumes a paused video and restarts one that played to the end`() {
        assertEquals(PlayAction.RESUME, status(playWhenReady = false).onPlay)
        assertEquals(PlayAction.RESTART, status(ended = true).onPlay)
        val pausedAtTheEnd = playbackStatus(false, false, false, false, false, positionMs = 89_900, durationMs = 90_000)
        assertEquals(PlayAction.RESTART, pausedAtTheEnd.onPlay)
    }

    @Test
    fun `the media session goes away at the end, and stays through a failure the player tries again after`() {
        assertTrue(status(opening = true).controllable)
        assertTrue(status(playWhenReady = false).controllable)
        assertFalse(status(ended = true).controllable)
        assertTrue(status(opening = true, failed = true).controllable)
    }
}
