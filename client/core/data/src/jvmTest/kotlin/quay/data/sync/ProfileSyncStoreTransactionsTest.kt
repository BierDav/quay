package quay.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

/**
 * PowerSync's SQLDelight driver lets every coroutine's query into an open SQLDelight transaction, on its connection and
 * thread, without the write lock. Two threads on one bundled-SQLite connection failed with "view videos is circularly
 * defined" or crashed, so stores refuse those transactions and progress saves no longer open one.
 */
class ProfileSyncStoreTransactionsTest {
    private val profileId = ProfileId("01950000-0000-7000-8000-000000000002")
    private val titleId = TitleId("01950000-0000-7000-8000-000000000001")

    @Test
    fun `stores refuse SQLDelight transactions`() = withStore { store ->
        assertFailsWith<UnsupportedOperationException> {
            store.session.database.transaction { }
        }
    }

    @Test
    fun `progress saves alongside screen queries keep every statement on the write lock`() = withStore { store ->
        val database = store.session.database
        val start = Instant.parse("2026-12-17T08:00:00Z")
        (0 until 8).map { worker ->
            async(Dispatchers.IO) {
                repeat(40) { step ->
                    if (worker % 2 == 0) {
                        OfflineFirstProgressRepository(database, Dispatchers.IO).saveProgress(
                            profileId = profileId,
                            titleId = titleId,
                            episodeId = null,
                            positionSeconds = step.toDouble(),
                            durationSeconds = if (worker == 0) 5_400.0 else null,
                            watched = false,
                            now = start,
                        )
                    } else {
                        database.titlesQueries.selectPlayableVideos(titleId.value).awaitAsList()
                        database.processingQueries.selectProcessingForTitle(titleId.value).awaitAsList()
                    }
                }
            }
        }.awaitAll()

        val slot = database.progressQueries.selectSlot(profileId.value, titleId.value, null).awaitAsOneOrNull()
        assertEquals(39.0, slot?.position_seconds)
        assertEquals(5_400.0, slot?.duration_seconds)
    }

    private fun withStore(block: suspend CoroutineScope.(ProfileSyncStore) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("quay-store-transactions")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = ProfileSyncStore.openLocal(
            profileId = profileId,
            connectionFactory = DatabaseDriverFactory(),
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )
        try {
            block(store)
        } finally {
            store.close()
            scope.cancel()
            dir.toFile().deleteRecursively()
        }
    }
}
