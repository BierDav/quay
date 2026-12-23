package quay.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import quay.data.TEST_PROFILE
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.withNewStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * PowerSync's SQLDelight driver let every coroutine's query into an open transaction, on its connection and thread,
 * which failed with "view videos is circularly defined" or crashed. Room gives each query a connection of its own.
 */
class ConcurrentQueriesTest {
    private val titleId = TitleId("01950000-0000-7000-8000-000000000001")
    private val now = Instant.parse("2026-12-17T08:00:00Z")

    @Test
    fun `a query during another coroutine's transaction neither waits for it nor sees its rows`() =
        withNewStore { store ->
            val database = store.session.database
            store.powerSync.writeTransactionAsync { transaction ->
                transaction.executeAsync(
                    "INSERT INTO titles (id, kind, original_title) VALUES (?, 'movie', 'Not committed yet')",
                    listOf(titleId.value),
                )
                val seen = async(Dispatchers.IO) { database.read { titles().has(titleId) } }
                assertEquals(false, seen.await())
            }
            assertEquals(true, database.read { titles().has(titleId) })
        }

    @Test
    fun `progress saves alongside screen queries lose nothing`() = withNewStore { store ->
        val database = store.session.database
        (0 until 8).map { worker ->
            async(Dispatchers.IO) {
                repeat(40) { step ->
                    if (worker % 2 == 0) {
                        OfflineFirstProgressRepository(database).saveProgress(
                            profileId = TEST_PROFILE,
                            titleId = titleId,
                            episodeId = null,
                            positionSeconds = step.toDouble(),
                            durationSeconds = if (worker == 0) 5_400.0 else null,
                            watched = false,
                            now = now,
                        )
                    } else {
                        database.read { titles().playableVideos(titleId) }
                        database.read { titles().episodes(titleId) }
                    }
                }
            }
        }.awaitAll()

        val slot = database.read { progress().slot(TEST_PROFILE, titleId, null) }
        assertEquals(39.0, slot?.positionSeconds)
        assertEquals(5_400.0, slot?.durationSeconds)
    }
}
