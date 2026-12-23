package quay.data.sync

import androidx.sqlite.SQLiteConnection
import com.powersync.DatabaseDriverFactory
import com.powersync.PersistentConnectionFactory
import com.powersync.PowerSyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import quay.data.TEST_PROFILE
import quay.data.db.LocalDatabase
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.withNewStore
import quay.data.withStore
import quay.data.withTempDir
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** Signing out closes the database while its pages are still on screen, and one may ask again just then. */
class ClosedProfileQueriesTest {
    private val title = TitleId("t")

    @Test
    fun `a query on a closed profile is cancelled, a write still fails`() = withNewStore { store ->
        val database = store.session.database
        store.close()

        assertFailsWith<CancellationException> { database.read { titles().episodes(title) } }
        assertFailsWith<CancellationException> { database.watch { titles().watchEpisodes(title) }.first() }
        assertFailsWith<PowerSyncException> { database.save() }
    }

    @Test
    fun `closing waits for the queries that run and cancels the rest`() = repeat(20) { round ->
        withNewStore { store ->
            val database = store.session.database
            val failures = ConcurrentLinkedQueue<Throwable>()
            val pages = List(8) { page ->
                launch(Dispatchers.IO) {
                    try {
                        while (true) {
                            if (page % 2 == 0) {
                                database.read { titles().episodes(title) }
                            } else {
                                database.watch { progress().ofProfile(TEST_PROFILE) }.first()
                            }
                            yield()
                        }
                    } catch (closed: CancellationException) {
                        throw closed
                    } catch (failure: Throwable) {
                        failures += failure
                    }
                }
            }
            val saving = launch(Dispatchers.IO) {
                val progress = OfflineFirstProgressRepository(database)
                try {
                    while (true) {
                        progress.saveProgress(TEST_PROFILE, title, null, 1.0, 2.0, false, Instant.fromEpochSeconds(1))
                    }
                } catch (_: PowerSyncException) {
                    // The write that came too late says so.
                }
            }
            delay((round * 5).milliseconds)
            store.close()
            pages.forEach { it.join() }
            saving.join()
            assertEquals(emptyList(), failures.toList())
        }
    }

    @Test
    fun `no connection outlives the profile, not even one whose query was cancelled while it opened`() = repeat(20) {
        val connections = CountingConnections()
        withTempDir { dir ->
            withStore(dir, connections = connections) { store ->
                val pages = List(8) {
                    launch(Dispatchers.IO) { store.session.database.read { titles().episodes(title) } }
                }
                delay(2.milliseconds)
                pages.forEach { it.cancel() }
            }
            assertEquals(0, connections.open.get(), "of ${connections.opened.get()} connections")
        }
    }

    @Test
    fun `a signed-out profile leaves no file behind`() = withTempDir { dir ->
        withStore(dir) { it.session.database.save() }
        profileDatabaseFiles(TEST_PROFILE).forEach { Files.deleteIfExists(dir.resolve(it)) }
        assertEquals(emptyList(), Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList() })
    }

    private suspend fun LocalDatabase.save() = saveProgress(
        id = "s",
        profileId = TEST_PROFILE,
        titleId = title,
        episodeId = null,
        positionSeconds = 1.0,
        durationSeconds = null,
        watched = false,
        now = Instant.parse("2026-12-17T08:00:00Z"),
    )
}

private class CountingConnections : PersistentConnectionFactory {
    private val real = DatabaseDriverFactory()
    val opened = AtomicInteger()
    val open = AtomicInteger()

    override fun resolveDefaultDatabasePath(dbFilename: String) = real.resolveDefaultDatabasePath(dbFilename)

    override fun openInMemoryConnection() = real.openInMemoryConnection()

    override fun openConnection(path: String, openFlags: Int): SQLiteConnection {
        val connection = real.openConnection(path, openFlags)
        opened.incrementAndGet()
        open.incrementAndGet()
        return object : SQLiteConnection by connection {
            override fun close() {
                connection.close()
                open.decrementAndGet()
            }
        }
    }
}
