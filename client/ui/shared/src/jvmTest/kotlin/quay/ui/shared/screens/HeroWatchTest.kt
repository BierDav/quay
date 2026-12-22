package quay.ui.shared.screens

import quay.data.db.SelectForTitle
import quay.data.db.SelectShowEpisodes
import quay.data.model.LocalizedText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class HeroWatchTest {
    private val at = Instant.parse("2026-12-13T04:00:00Z")

    private fun episode(season: Long, number: Long) = SelectShowEpisodes(
        id = "e$season-$number",
        season_number = season,
        episode_number = number,
        name = LocalizedText(en = "Episode $number"),
        still = null,
        air_date = null,
        runtime_minutes = 50,
        video_id = "v$season-$number",
        live = false,
    )

    private fun progress(episodeId: String?, position: Double, duration: Double?, watched: Boolean) = SelectForTitle(
        id = "p-$episodeId",
        profile_id = "profile",
        title_id = "title",
        episode_id = episodeId,
        position_seconds = position,
        duration_seconds = duration,
        watched = watched,
        created_at = at,
        updated_at = at,
    )

    private val episodes = listOf(episode(1, 1), episode(1, 2), episode(2, 1), episode(2, 2))

    @Test
    fun `a show nobody started offers to start at its first episode`() {
        assertEquals(HeroWatch(started = false, season = 1, episode = 1), heroWatch(true, episodes, emptyList(), null))
    }

    @Test
    fun `a started show continues at the episode the title page resumes`() {
        val progress = listOf(
            progress("e1-1", 3000.0, 3000.0, watched = true),
            progress("e1-2", 3000.0, 3000.0, watched = true),
        )
        assertEquals(HeroWatch(started = true, season = 2, episode = 1), heroWatch(true, episodes, progress, null))
    }

    @Test
    fun `a movie under way continues with the time left`() {
        val progress = listOf(progress(null, position = 3000.0, duration = 6000.0, watched = false))
        assertEquals(
            HeroWatch(started = true, remainingMinutes = 50, runtimeMinutes = 101),
            heroWatch(false, emptyList(), progress, runtimeMinutes = 101),
        )
    }

    @Test
    fun `a movie not started or already watched starts over with its runtime`() {
        val watched = listOf(progress(null, position = 6000.0, duration = 6000.0, watched = true))
        val fresh = HeroWatch(started = false, runtimeMinutes = 101)
        assertEquals(fresh, heroWatch(false, emptyList(), emptyList(), runtimeMinutes = 101))
        assertEquals(fresh, heroWatch(false, emptyList(), watched, runtimeMinutes = 101))
    }

    @Test
    fun `the age badge names the minimum age or keeps the raw label`() {
        assertEquals("12+", ageRatingText(12, "12"))
        assertEquals("0+", ageRatingText(0, "o.Al."))
        assertEquals("PG", ageRatingText(null, "PG"))
        assertEquals(null, ageRatingText(null, " "))
    }
}
