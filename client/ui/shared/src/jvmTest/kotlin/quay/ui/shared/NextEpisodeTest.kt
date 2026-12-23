package quay.ui.shared

import quay.data.model.EpisodeId
import quay.data.model.LocalizedText
import quay.data.model.ShowEpisode
import quay.data.model.TitleId
import quay.data.model.VideoId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NextEpisodeTest {
    @Test
    fun rejectedHandoffCanBeRetriedAfterReturningToFullscreen() {
        val state = NextEpisodeState(positionMs = { 599_000L }, durationMs = { 600_000L })
        state.next = PlaybackRequest("show", "episode", "video", "Show", subtitle = null)
        state.enabled = true
        var acceptsHandoff = false
        var attempts = 0
        state.advance = {
            attempts++
            acceptsHandoff
        }
        state.play()
        state.enabled = false
        assertFalse(state.visible)
        state.enabled = true
        assertTrue(state.visible)
        acceptsHandoff = true
        state.play()
        state.play()
        assertFalse(state.visible)
        assertEquals(2, attempts)
    }

    private fun episode(season: Int, number: Int, video: Boolean = true) = ShowEpisode(
        id = EpisodeId("e$season-$number"),
        titleId = TitleId("show"),
        seasonNumber = season,
        episodeNumber = number,
        name = LocalizedText(en = "Episode $number"),
        still = null,
        airDate = null,
        runtimeMinutes = 50,
        videoId = if (video) VideoId("v$season-$number") else null,
        live = false,
    )

    @Test
    fun `the credits begin at the outro, or near the end without one`() {
        val hour = 60 * 60_000L
        assertEquals(hour - 90_000, NextEpisodeTiming.creditsStart(hour - 90_000, hour))
        assertEquals(hour - NextEpisodeTiming.FALLBACK_CREDITS_MS, NextEpisodeTiming.creditsStart(null, hour))
        // An outro past the end is no outro.
        assertEquals(hour - NextEpisodeTiming.FALLBACK_CREDITS_MS, NextEpisodeTiming.creditsStart(hour + 5, hour))
        assertNull(NextEpisodeTiming.creditsStart(null, 0), "the length is not known yet")
        assertNull(NextEpisodeTiming.creditsStart(null, 90_000), "too short a video for a guess")
    }

    @Test
    fun `the next episode is the next one with a video, across seasons`() {
        val episodes = listOf(
            episode(1, 1),
            episode(1, 2),
            episode(1, 3, video = false),
            episode(2, 1),
        )
        assertEquals("e1-2", followingEpisode(episodes, EpisodeId("e1-1"))?.id?.value)
        assertEquals(
            "e2-1",
            followingEpisode(episodes, EpisodeId("e1-2"))?.id?.value,
            "skips the episode without a video",
        )
        assertNull(followingEpisode(episodes, EpisodeId("e2-1")), "the last episode has none")
        assertNull(followingEpisode(episodes, EpisodeId("elsewhere")))
    }
}
