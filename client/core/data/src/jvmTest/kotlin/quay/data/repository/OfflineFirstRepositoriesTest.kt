package quay.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.cash.turbine.test
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import quay.data.db.QuayDatabase
import quay.data.db.createQuayDatabase
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class OfflineFirstRepositoriesTest {
    @Test
    fun `watchLibrary and watchProfileProgress emit reactively and update slots in place`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        QuayDatabase.Schema.create(driver).await()
        val db = createQuayDatabase(driver)

        val libraryRepo = OfflineFirstLibraryRepository(db, dispatcher)
        val progressRepo = OfflineFirstProgressRepository(
            database = db,
            ioDispatcher = dispatcher,
        )
        val t1 = Instant.parse("2026-12-13T04:00:00Z")
        val t2 = Instant.parse("2026-12-13T04:05:00Z")
        val titleId = "01950000-0000-7000-8000-000000000001"
        val profileId = ProfileId("01950000-0000-7000-8000-000000000002")
        val episodeId = EpisodeId("01950000-0000-7000-8000-000000000004")

        libraryRepo.watchLibrary().test {
            assertEquals(emptyList(), awaitItem())

            // Simulate PowerSync replicating a title row using PostgreSQL TIMESTAMPTZ formatting.
            driver.execute(
                identifier = null,
                sql = """
                    INSERT INTO titles (
                        id, kind, tmdb_id, imdb_id, original_title, original_language,
                        name, overview, tagline, genres, year, runtime_minutes,
                        poster, backdrop, logo, status, fetched_at, added_at, updated_at
                    ) VALUES (
                        '$titleId', 'movie', 603, 'tt0133093', 'The Matrix', 'en',
                        '{"de":"Matrix","en":"The Matrix"}',
                        '{"en":"A computer hacker learns the truth."}',
                        '{"en":"Free your mind."}',
                        '[{"de":"Science-Fiction","en":"Science Fiction"}]',
                        1999, 136,
                        '{"en":"/poster.jpg"}', '/backdrop.jpg', '{}', 'Released',
                        '2026-12-13 04:00:00+00', '2026-12-13 04:00:00+00', '2026-12-13 04:00:00+00'
                    )
                """.trimIndent(),
                parameters = 0,
            ).await()
            driver.notifyListeners("titles")

            val items = awaitItem()
            assertEquals(1, items.size)
            assertEquals("Matrix", items.first().name.resolve("de"))
            assertEquals("The Matrix", items.first().name.resolve("en"))
            assertEquals(1, items.first().slotCount)
            assertEquals(0, items.first().availableCount)
            cancelAndIgnoreRemainingEvents()
        }

        progressRepo.watchProfileProgress(profileId).test {
            assertEquals(emptyList(), awaitItem())

            val createdId = progressRepo.saveProgress(
                profileId = profileId,
                titleId = TitleId(titleId),
                episodeId = episodeId,
                positionSeconds = 305.5,
                durationSeconds = 2700.0,
                watched = false,
                now = t1,
            )
            assertEquals("3b9428af-cdac-5254-aac3-5ea6453c672c", createdId)

            val firstEmit = awaitItem()
            assertEquals(1, firstEmit.size)
            assertEquals(createdId, firstEmit.first().id)
            assertEquals(305.5, firstEmit.first().positionSeconds)
            assertEquals(2700.0, firstEmit.first().durationSeconds)
            assertEquals(false, firstEmit.first().watched)

            // Updating the same slot must reuse the existing row ID, preserve duration when null,
            // and never duplicate the row locally.
            val updatedId = progressRepo.saveProgress(
                profileId = profileId,
                titleId = TitleId(titleId),
                episodeId = episodeId,
                positionSeconds = 612.25,
                durationSeconds = null,
                watched = true,
                now = t2,
            )
            assertEquals(createdId, updatedId)

            val secondEmit = awaitItem()
            assertEquals(1, secondEmit.size)
            assertEquals(createdId, secondEmit.first().id)
            assertEquals(612.25, secondEmit.first().positionSeconds)
            assertEquals(2700.0, secondEmit.first().durationSeconds)
            assertEquals(true, secondEmit.first().watched)
            assertEquals(t2, secondEmit.first().updatedAt)
            cancelAndIgnoreRemainingEvents()
        }

        driver.close()
    }

    @Test
    fun `two offline devices creating progress for the same slot generate the same deterministic ID`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceADriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val deviceBDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        QuayDatabase.Schema.create(deviceADriver).await()
        QuayDatabase.Schema.create(deviceBDriver).await()

        val repoA = OfflineFirstProgressRepository(createQuayDatabase(deviceADriver), dispatcher)
        val repoB = OfflineFirstProgressRepository(createQuayDatabase(deviceBDriver), dispatcher)
        val profileId = ProfileId("01950000-0000-7000-8000-000000000002")
        val titleId = TitleId("01950000-0000-7000-8000-000000000001")
        val episodeId = EpisodeId("01950000-0000-7000-8000-000000000004")
        val now = Instant.parse("2026-12-13T04:00:00Z")

        val idA = repoA.saveProgress(profileId, titleId, episodeId, 120.0, 2700.0, false, now)
        val idB = repoB.saveProgress(profileId, titleId, episodeId, 240.0, 2700.0, false, now)
        assertEquals("3b9428af-cdac-5254-aac3-5ea6453c672c", idA)
        assertEquals(idA, idB)

        deviceADriver.close()
        deviceBDriver.close()
    }

    @Test
    fun `watchProfileProgress orders mixed PostgreSQL and ISO timestamps chronologically`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        QuayDatabase.Schema.create(driver).await()
        val db = createQuayDatabase(driver)
        val progressRepo = OfflineFirstProgressRepository(db, dispatcher)

        val profileId = ProfileId("01950000-0000-7000-8000-000000000010")
        val titleOlderPg = "01950000-0000-7000-8000-000000000011"
        val titleMiddleIso = "01950000-0000-7000-8000-000000000012"
        val titleOffsetPg = "01950000-0000-7000-8000-000000000013"
        val titleNewestPg = "01950000-0000-7000-8000-000000000014"

        driver.execute(
            identifier = null,
            sql = """
                INSERT INTO progress (
                    id, profile_id, title_id, episode_id, position_seconds, duration_seconds,
                    watched, created_at, updated_at
                ) VALUES
                ('row-older', '${profileId.value}', '$titleOlderPg', NULL, 10.0, 100.0, 0,
                 '2026-12-13 04:00:00+00', '2026-12-13 04:00:00+00'),
                ('row-middle', '${profileId.value}', '$titleMiddleIso', NULL, 20.0, 100.0, 0,
                 '2026-12-13T04:05:00.250Z', '2026-12-13T04:05:00.250Z'),
                ('row-offset', '${profileId.value}', '$titleOffsetPg', NULL, 25.0, 100.0, 0,
                 '2026-12-12 23:07:00-05', '2026-12-12 23:07:00-05'),
                ('row-newest', '${profileId.value}', '$titleNewestPg', NULL, 30.0, 100.0, 0,
                 '2026-12-13 04:10:00.500000+00', '2026-12-13 04:10:00.500000+00')
            """.trimIndent(),
            parameters = 0,
        ).await()

        progressRepo.watchProfileProgress(profileId).test {
            val ordered = awaitItem()
            assertEquals(listOf("row-newest", "row-offset", "row-middle", "row-older"), ordered.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }

        driver.close()
    }
}
