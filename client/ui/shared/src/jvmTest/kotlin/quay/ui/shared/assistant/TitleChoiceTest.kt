package quay.ui.shared.assistant

import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.MOVIE
import quay.ui.shared.PROFILE
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.SHOW
import quay.ui.shared.TS
import quay.ui.shared.episodeId
import quay.ui.shared.episodeVideo
import quay.ui.shared.seed
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What an assistant's words for something to play come to, in a library with a few Christmas films and a show. */
class TitleChoiceTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore

    @BeforeTest
    fun setUp() = runBlocking {
        dbDir = Files.createTempDirectory("quay-assistant-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        film(KEVIN, 771, de = "Kevin – Allein zu Haus", en = "Home Alone", year = 1990)
        film(KEVIN_2, 772, de = "Kevin – Allein in New York", en = "Home Alone 2: Lost in New York", year = 1992)
        film(GRINCH, 8871, de = "Der Grinch", en = "How the Grinch Stole Christmas", year = 2000)
        film(GRINCH_2018, 360920, de = "Der Grinch", en = "The Grinch", year = 2018, playable = false)
    }

    @AfterTest
    fun tearDown() = runBlocking {
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Unit
    }

    private suspend fun film(id: String, tmdb: Int, de: String, en: String, year: Int, playable: Boolean = true) {
        store.powerSync.execute(
            """
            INSERT INTO titles (id, kind, tmdb_id, imdb_id, original_title, original_language, name, overview, tagline,
                genres, year, runtime_minutes, poster, backdrop, logo, status, fetched_at, added_at, updated_at)
            VALUES ('$id', 'movie', $tmdb, NULL, '$en', 'en', '{"de":"$de","en":"$en"}', '{}', '{}', '[]', $year, 100,
                '{}', NULL, '{}', 'Released', '$TS', '$TS', '$TS')
            """.trimIndent(),
        )
        if (playable) video("v-$id", id, episode = null)
    }

    private suspend fun video(id: String, title: String, episode: String?) = store.powerSync.execute(
        """
        INSERT INTO videos (id, title_id, episode_id, state, size_bytes, duration_seconds, video, audio, subtitles,
            created_at, updated_at)
        VALUES ('$id', '$title', ${episode?.let { "'$it'" } ?: "NULL"}, 'ready', 1, 6000, NULL, '[]', '[]', '$TS',
            '$TS')
        """.trimIndent(),
    )

    private suspend fun secondSeason(playable: Boolean = true) {
        store.powerSync.execute(
            """
            INSERT INTO seasons (id, title_id, number, name, overview, poster, air_date, created_at, updated_at)
            VALUES ('s2', '$SHOW', 2, '{"en":"Season 2"}', '{}', NULL, NULL, '$TS', '$TS')
            """.trimIndent(),
        )
        for (n in 1..2) {
            store.powerSync.execute(
                """
                INSERT INTO episodes (id, season_id, title_id, number, name, overview, still, air_date,
                    runtime_minutes, created_at, updated_at)
                VALUES ('s2e$n', 's2', '$SHOW', $n, '{"en":"Again $n"}', '{}', NULL, NULL, 50, '$TS', '$TS')
                """.trimIndent(),
            )
            if (playable) video("s2v$n", SHOW, "s2e$n")
        }
    }

    private suspend fun watched(episode: Int, at: String) = store.powerSync.execute(
        "UPDATE progress SET watched = 1, updated_at = '$at' WHERE episode_id = '${episodeId(episode)}'",
    )

    private fun choose(text: String, season: Int? = null, episode: Int? = null, language: String = "en") =
        runBlocking { store.chooseTitle(text, season, episode, language) }

    private fun ready(text: String, season: Int? = null, episode: Int? = null, language: String = "en") =
        assertIs<TitleChoice.Ready>(choose(text, season, episode, language))

    @Test
    fun `a film is found by its German or English name or its ID, and named in the owner's language`() {
        for (words in listOf("Home Alone", "home alone", "Kevin allein zu Haus", KEVIN, "Home Alone (1990)")) {
            val choice = ready(words, language = "de")
            assertEquals(KEVIN, choice.title.id.value, words)
            assertEquals("v-$KEVIN", choice.request.videoId, words)
            assertEquals("Kevin – Allein zu Haus", choice.request.title)
            assertEquals(null, choice.request.startPositionSeconds, "it goes on where the profile left off")
        }
        assertEquals("Home Alone", ready("Kevin allein zu Haus").request.title)
    }

    @Test
    fun `one hit for part of a name plays, several are for the caller to choose from`() {
        assertEquals(KEVIN_2, ready("lost in new york").title.id.value)
        val several = assertIs<TitleChoice.SeveralTitles>(choose("Kevin"))
        assertEquals(setOf(KEVIN, KEVIN_2), several.titles.map { it.id.value }.toSet())
    }

    @Test
    fun `versions of one name are told apart by their year`() {
        val several = assertIs<TitleChoice.SeveralTitles>(choose("Der Grinch"))
        assertEquals(setOf<Int?>(2000, 2018), several.titles.map { it.year }.toSet())
        assertEquals(GRINCH, ready("Der Grinch 2000").title.id.value)
        assertIs<TitleChoice.NotAvailable>(choose("Der Grinch (2018)"))
        assertEquals(TitleChoice.NoSuchTitle, choose("Der Grinch (1966)"))
    }

    @Test
    fun `nothing by that name, or an episode of a film, is said so`() {
        assertEquals(TitleChoice.NoSuchTitle, choose("Die Hard"))
        assertEquals(TitleChoice.NoSuchTitle, choose("  "))
        assertIs<TitleChoice.NotAShow>(choose("Home Alone", season = 1, episode = 2))
    }

    @Test
    fun `a show goes on with the episode in progress, not its first`() {
        val choice = ready("Test Show")
        assertEquals(episodeId(2), choice.request.episodeId)
        assertEquals(episodeVideo(2), choice.request.videoId)
        assertEquals("S01E02", choice.request.subtitle)
        assertEquals(2, choice.episode?.episodeNumber)
    }

    @Test
    fun `after a finished episode the next one plays, across seasons too`() = runBlocking {
        watched(2, "2026-12-13 07:00:00+00")
        assertEquals(episodeId(3), ready("Test Show").request.episodeId)

        secondSeason()
        store.powerSync.execute(
            """
            INSERT INTO progress (id, profile_id, title_id, episode_id, position_seconds, duration_seconds,
                duration_updated_at, watched, created_at, updated_at)
            VALUES ('p7', '$PROFILE', '$SHOW', '${episodeId(7)}', 3000, 3000, NULL, 1, '$TS', '2026-12-13 08:00:00+00')
            """.trimIndent(),
        )
        assertEquals("s2e1", ready("Test Show").request.episodeId)
    }

    @Test
    fun `an episode asked for plays, whatever was watched`() = runBlocking<Unit> {
        assertEquals(episodeId(5), ready("Test Show", season = 1, episode = 5).request.episodeId)
        assertEquals(episodeId(5), ready("Test Show", episode = 5).request.episodeId, "a single season is meant")

        secondSeason()
        assertEquals("s2e2", ready("Test Show", season = 2, episode = 2).request.episodeId)
        assertEquals("s2e1", ready("Test Show", season = 2).request.episodeId, "a season starts at its next episode")
        assertEquals(episodeId(2), ready("Test Show", season = 1).request.episodeId)
        assertEquals(listOf(1, 2), assertIs<TitleChoice.SeasonNeeded>(choose("Test Show", episode = 1)).seasons)
        val missing = assertIs<TitleChoice.NoSuchEpisode>(choose("Test Show", season = 3, episode = 1))
        assertEquals(listOf(1, 2), missing.seasons)
    }

    /** The second season with both episodes watched, each last at that hour. */
    private suspend fun secondSeasonWatched(firstAt: Int, secondAt: Int) {
        secondSeason()
        listOf(firstAt, secondAt).forEachIndexed { index, hour ->
            val n = index + 1
            store.powerSync.execute(
                """
                INSERT INTO progress (id, profile_id, title_id, episode_id, position_seconds, duration_seconds,
                    duration_updated_at, watched, created_at, updated_at)
                VALUES ('s2p$n', '$PROFILE', '$SHOW', 's2e$n', 2900, 3000, NULL, 1, '$TS', '2026-12-13 $hour:00:00+00')
                """.trimIndent(),
            )
        }
    }

    @Test
    fun `a season being watched again goes on with its next episode`() = runBlocking {
        secondSeasonWatched(firstAt = 13, secondAt = 12)
        assertEquals("s2e2", ready("Test Show", season = 2).request.episodeId)
    }

    @Test
    fun `a season watched to its end starts over when it is asked for`() = runBlocking {
        secondSeasonWatched(firstAt = 11, secondAt = 12)
        val again = ready("Test Show", season = 2).request
        assertEquals("s2e1", again.episodeId)
        assertEquals(0.0, again.startPositionSeconds)
    }

    @Test
    fun `the last episode of a season goes on where it is being watched again`() = runBlocking {
        secondSeasonWatched(firstAt = 11, secondAt = 12)
        store.powerSync.execute("UPDATE progress SET position_seconds = 1500 WHERE id = 's2p2'")
        assertEquals("s2e2", ready("Test Show", season = 2).request.episodeId)

        // Marked as watched, or imported so.
        store.powerSync.execute("UPDATE progress SET position_seconds = 0, duration_seconds = NULL WHERE id = 's2p2'")
        assertEquals("s2e1", ready("Test Show", season = 2).request.episodeId)
    }

    /** That film's position was last saved then. */
    private suspend fun left(film: String, atSeconds: Int, time: String) = store.powerSync.execute(
        """
        INSERT INTO progress (id, profile_id, title_id, episode_id, position_seconds, duration_seconds,
            duration_updated_at, watched, created_at, updated_at)
        VALUES ('at-$film', '$PROFILE', '$film', NULL, $atSeconds, 6000, NULL, 0, '$TS', '2026-12-13 $time:00+00')
        """.trimIndent(),
    )

    private fun pausedAt(film: String, seconds: Double) =
        PlaybackRequest(film, null, "v-$film", "", null, startPositionSeconds = seconds)

    @Test
    fun `of two paused films the one whose position was saved last was watched last`() = runBlocking {
        val here = pausedAt(KEVIN, 600.0)
        val there = pausedAt(KEVIN_2, 40.0)
        left(KEVIN, 600, "20:00")
        assertFalse(store.watchedLater(here, there), "nothing saved there yet: it was only just started")

        left(KEVIN_2, 40, "20:05")
        assertFalse(store.watchedLater(here, there), "there after here")
        assertTrue(store.watchedLater(there, here), "here after there")
    }

    @Test
    fun `of one film paused on two devices the one that stands where it was saved was watched last`() = runBlocking {
        left(KEVIN, 3600, "20:00")
        assertTrue(store.watchedLater(here = pausedAt(KEVIN, 3600.2), there = pausedAt(KEVIN, 1200.0)))
        assertFalse(store.watchedLater(here = pausedAt(KEVIN, 1200.0), there = pausedAt(KEVIN, 3600.2)))
    }

    @Test
    fun `an episode without a video is not available, rather than another one played`() = runBlocking<Unit> {
        secondSeason(playable = false)
        assertIs<TitleChoice.NotAvailable>(choose("Test Show", season = 2, episode = 1))
    }

    @Test
    fun `what to go on with is what was watched last, without what is finished`() = runBlocking {
        assertEquals(listOf(SHOW, MOVIE), store.continueWatching("en").map { it.title.id.value })

        store.powerSync.execute("UPDATE progress SET updated_at = '2026-12-13 09:00:00+00' WHERE id = 'p3'")
        assertEquals(listOf(MOVIE, SHOW), store.continueWatching("en").map { it.title.id.value })

        store.powerSync.execute("UPDATE progress SET watched = 1 WHERE id = 'p3'")
        assertEquals(listOf(SHOW), store.continueWatching("en").map { it.title.id.value })
    }

    @Test
    fun `after what just ended elsewhere comes the next, though this device has not heard of the end`() = runBlocking {
        fun ended(title: String, episode: Int?) =
            PlaybackRequest(title, episode?.let(::episodeId), episode?.let(::episodeVideo) ?: "v", "", null)

        // Here the second episode and the film are still half watched.
        assertEquals(episodeId(4), store.goOnAfter(ended(SHOW, 3), "en")?.episodeId)
        assertEquals(episodeId(2), store.goOnAfter(ended(MOVIE, null), "en")?.episodeId, "a film leads to the rest")
        assertEquals(MOVIE, store.goOnAfter(ended(SHOW, 7), "en")?.titleId, "nothing follows the last episode")
        assertEquals(episodeId(2), store.goOnAfter(null, "en")?.episodeId)
    }

    private companion object {
        const val KEVIN = "01950000-0000-7000-8000-000000000301"
        const val KEVIN_2 = "01950000-0000-7000-8000-000000000302"
        const val GRINCH = "01950000-0000-7000-8000-000000000303"
        const val GRINCH_2018 = "01950000-0000-7000-8000-000000000304"
    }
}
