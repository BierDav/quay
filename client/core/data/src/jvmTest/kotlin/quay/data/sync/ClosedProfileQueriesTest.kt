package quay.data.sync

import app.cash.sqldelight.async.coroutines.awaitAsList
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant

/** Signing out closes the database while its pages are still on screen, and one may ask again just then. */
class ClosedProfileQueriesTest {
    @Test
    fun `a query on a closed profile is cancelled, a write still fails`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("quay-closed-profile")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = ProfileSyncStore.openLocal(
                profileId = ProfileId("p"),
                connectionFactory = DatabaseDriverFactory(),
                scope = scope,
                options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
            )
            val database = store.session.database
            store.close()

            assertFailsWith<CancellationException> { database.titlesQueries.selectShowEpisodes("t").awaitAsList() }
            assertFailsWith<PowerSyncException> {
                database.progressQueries.saveSlot(
                    id = "s",
                    profileId = "p",
                    titleId = "t",
                    episodeId = null,
                    positionSeconds = 1.0,
                    durationSeconds = null,
                    now = Instant.parse("2026-12-17T08:00:00Z"),
                    watched = false,
                )
            }
        } finally {
            scope.cancel()
            dir.toFile().deleteRecursively()
        }
    }
}
