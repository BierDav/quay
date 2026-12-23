package quay.data.repository

import androidx.paging.testing.asSnapshot
import app.cash.turbine.test
import kotlinx.coroutines.flow.first
import quay.data.TEST_PROFILE
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.withNewStore
import quay.data.withStore
import quay.data.withTempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class OfflineFirstRepositoriesTest {
    @Test
    fun `the library and the profile's progress emit reactively and update slots in place`() = withNewStore { store ->
        val database = store.session.database
        val library = OfflineFirstLibraryRepository(database)
        val progress = OfflineFirstProgressRepository(database)
        val t1 = Instant.parse("2026-12-13T04:00:00Z")
        val t2 = Instant.parse("2026-12-13T04:05:00Z")
        val titleId = TitleId("01950000-0000-7000-8000-000000000001")
        val episodeId = EpisodeId("01950000-0000-7000-8000-000000000004")

        library.watchNewest(10).test {
            assertEquals(emptyList(), awaitItem())

            // Simulate PowerSync replicating a title row using PostgreSQL TIMESTAMPTZ formatting.
            store.powerSync.execute(
                """
                    INSERT INTO titles (
                        id, kind, tmdb_id, imdb_id, original_title, original_language,
                        name, overview, tagline, genres, year, runtime_minutes,
                        poster, backdrop, logo, status, fetched_at, added_at, updated_at
                    ) VALUES (
                        '${titleId.value}', 'movie', 603, 'tt0133093', 'The Matrix', 'en',
                        '{"de":"Matrix","en":"The Matrix"}',
                        '{"en":"A computer hacker learns the truth."}',
                        '{"en":"Free your mind."}',
                        '[{"de":"Science-Fiction","en":"Science Fiction"}]',
                        1999, 136,
                        '{"en":"/poster.jpg"}', '/backdrop.jpg', '{}', 'Released',
                        '2026-12-13 04:00:00+00', '2026-12-13 04:00:00+00', '2026-12-13 04:00:00+00'
                    )
                """.trimIndent(),
            )

            val item = awaitItem().single()
            assertEquals("Matrix", item.name.resolve("de"))
            assertEquals("The Matrix", item.name.resolve("en"))
            assertEquals(1, item.slotCount)
            assertEquals(0, item.availableCount)
            assertEquals(listOf(item), library.watchLibrary().asSnapshot())
        }

        val title = library.watchTitle(titleId).first()
        assertEquals("Science-Fiction", title?.genres?.single()?.resolve("de"))
        assertEquals(136, title?.runtimeMinutes)

        progress.watchProfileProgress(TEST_PROFILE).test {
            assertEquals(emptyList(), awaitItem())

            val createdId = progress.saveProgress(TEST_PROFILE, titleId, episodeId, 305.5, 2700.0, false, t1)
            assertEquals("3b9428af-cdac-5254-aac3-5ea6453c672c", createdId)

            val first = awaitItem().single()
            assertEquals(createdId, first.id)
            assertEquals(305.5, first.positionSeconds)
            assertEquals(2700.0, first.durationSeconds)
            assertEquals(false, first.watched)

            // Updating the same slot must reuse the existing row ID, preserve duration when null,
            // and never duplicate the row locally.
            val updatedId = progress.saveProgress(TEST_PROFILE, titleId, episodeId, 612.25, null, true, t2)
            assertEquals(createdId, updatedId)

            val second = awaitItem().single()
            assertEquals(createdId, second.id)
            assertEquals(612.25, second.positionSeconds)
            assertEquals(2700.0, second.durationSeconds)
            assertEquals(true, second.watched)
            assertEquals(t2, second.updatedAt)
        }
    }

    @Test
    fun `a search finds titles by the start of any of their words, in any language`() = withNewStore { store ->
        suspend fun title(id: String, original: String, names: String) = store.powerSync.execute(
            "INSERT INTO titles (id, kind, tmdb_id, original_title, name) VALUES (?, 'movie', 7, ?, ?)",
            listOf(id, original, names),
        )
        title("bay", "La Baie", """{"de":"Die Bucht der Träume","en":"The Bay of Dreams"}""")
        title("bee", "Bees", """{"de":"Bienen","en":"Bees at Work"}""")
        title("tea", "茶の時間", """{"en":"Tea O'Clock: Part 2"}""")
        title("beef", "𠮷野家", """{"en":"Caféine","hi":"हिन्दी"}""")

        suspend fun search(text: String) = store.session.database.searchTitles(text, 10).map { it.summary.id.value }
        assertEquals(listOf("bay"), search("traume"), "without its accent")
        assertEquals(listOf("bay"), search("  DREA bay "), "two words in any order")
        assertEquals(listOf("bay"), search("baie"), "the original title")
        assertEquals(setOf("bay", "bee"), search("b").toSet())
        assertEquals(listOf("tea"), search("o'clock - 2"))
        assertEquals(listOf("tea"), search("茶"))
        assertEquals(listOf("bay"), search("Tra\u0308ume"), "an accent typed as a character of its own")
        assertEquals(listOf("beef"), search("Cafe\u0301ine"))
        assertEquals(listOf("beef"), search("हिन्दी"), "vowel signs, which are no letters")
        assertEquals(listOf("beef"), search("𠮷野家"), "a character outside the basic plane")
        assertEquals(listOf("beef"), search("𠮷野"))
        assertEquals(listOf("bay"), search("bay 😀"), "an emoji is no word")
        assertEquals(listOf("tea"), search("tea😀o'clock"), "nor part of one")
        assertEquals(emptyList(), search("dreams at"), "one word of each title is no match")
        val nothing = listOf("", "  ", "\"", "*", "-", "' OR 1=1", "😀", "\u0308", "\uD842", "\uDFB7 \uD842")
        for (none in nothing) assertEquals(emptyList(), search(none), none)

        store.powerSync.execute("""UPDATE titles SET name = '{"en":"Renamed"}' WHERE id = 'bay'""")
        assertEquals(emptyList(), search("dreams"))
        assertEquals(listOf("bay"), search("renamed"))
        store.powerSync.execute("DELETE FROM titles WHERE id = 'bay'")
        assertEquals(emptyList(), search("renamed"))
    }

    @Test
    fun `two offline devices creating progress for the same slot generate the same deterministic ID`() {
        val titleId = TitleId("01950000-0000-7000-8000-000000000001")
        val episodeId = EpisodeId("01950000-0000-7000-8000-000000000004")
        val now = Instant.parse("2026-12-13T04:00:00Z")
        listOf(120.0, 240.0).forEach { position ->
            withNewStore { store ->
                val id = OfflineFirstProgressRepository(store.session.database)
                    .saveProgress(TEST_PROFILE, titleId, episodeId, position, 2700.0, false, now)
                assertEquals("3b9428af-cdac-5254-aac3-5ea6453c672c", id)
            }
        }
    }

    @Test
    fun `watchProfileProgress orders mixed PostgreSQL and ISO timestamps chronologically`() = withTempDir { dir ->
        val profileId = ProfileId("01950000-0000-7000-8000-000000000010")
        withStore(dir, profileId) { store ->
            fun row(id: String, title: String, at: String) =
                "('$id', '${profileId.value}', '$title', NULL, 10.0, 100.0, 0, '$at', '$at')"
            store.powerSync.execute(
                """
                    INSERT INTO progress (
                        id, profile_id, title_id, episode_id, position_seconds, duration_seconds,
                        watched, created_at, updated_at
                    ) VALUES
                    ${row("row-older", "01950000-0000-7000-8000-000000000011", "2026-12-13 04:00:00+00")},
                    ${row("row-middle", "01950000-0000-7000-8000-000000000012", "2026-12-13T04:05:00.250Z")},
                    ${row("row-offset", "01950000-0000-7000-8000-000000000013", "2026-12-12 23:07:00-05")},
                    ${row("row-newest", "01950000-0000-7000-8000-000000000014", "2026-12-13 04:10:00.500000+00")}
                """.trimIndent(),
            )

            val ordered = OfflineFirstProgressRepository(store.session.database)
                .watchProfileProgress(profileId).first()
            assertEquals(listOf("row-newest", "row-offset", "row-middle", "row-older"), ordered.map { it.id })
        }
    }
}
