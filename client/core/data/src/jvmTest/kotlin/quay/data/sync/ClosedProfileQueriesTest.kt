package quay.data.sync

import androidx.paging.LoadState
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import com.powersync.DatabaseDriverFactory
import com.powersync.PersistentConnectionFactory
import com.powersync.PowerSyncException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import quay.data.TEST_PROFILE
import quay.data.db.LocalDatabase
import quay.data.model.TitleId
import quay.data.model.TitleSummary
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Signing out closes the database while its pages are still on screen, and one may ask again just then. */
class ClosedProfileQueriesTest {
    private val title = TitleId("t")

    @Test
    fun `a query on a closed profile is cancelled, a write still fails`() = withNewStore { store ->
        val database = store.session.database
        val library = database.pages { titles().library() }
        store.close()

        assertFailsWith<CancellationException> { database.read { titles().episodes(title) } }
        assertFailsWith<CancellationException> { database.watch { titles().watchEpisodes(title) }.first() }
        assertFailsWith<CancellationException> { library.first() }
        assertFailsWith<CancellationException> { database.pages { titles().watchlist(TEST_PROFILE) }.first() }
        assertFailsWith<PowerSyncException> { database.save() }
    }

    @Test
    fun `a list on screen keeps its cards while its profile closes, and ends quietly`() = withNewStore { store ->
        store.powerSync.execute(
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 500) " +
                "INSERT INTO titles (id, kind, original_title) SELECT 'film-' || i, 'movie', 'Film ' || i FROM n",
        )
        val failures = ConcurrentLinkedQueue<Throwable>()
        val screen = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, failure -> failures += failure },
        )
        val list = object : PagingDataPresenter<TitleSummary>(Dispatchers.Default) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<TitleSummary>) = Unit
        }
        val showing = screen.launch {
            store.session.database.pages { titles().library() }.collectLatest { list.collectFrom(it) }
        }
        withTimeout(10.seconds) { list.loadStateFlow.first { it?.append is LoadState.NotLoading && list.size == 500 } }
        val shown = list.snapshot().items
        store.close()

        list[shown.lastIndex] // Scrolled to the end of what is loaded.
        withTimeout(10.seconds) { list.loadStateFlow.first { it?.append is LoadState.Error } }
        assertEquals(shown, list.snapshot().items)

        list[499] // Jumped far past it, which starts the list anew.
        withTimeout(10.seconds) { showing.join() }
        assertEquals(shown, list.snapshot().items)
        assertEquals(emptyList(), failures.toList())
        screen.cancel()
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
    fun `closing waits for a query even while SQLite opens no more connections`() {
        val connections = CountingConnections()
        withTempDir { dir ->
            withStore(dir, connections = connections) { store ->
                val started = CompletableDeferred<Unit>()
                val goOn = CompletableDeferred<Unit>()
                val query = async(Dispatchers.IO) {
                    store.session.database.read {
                        useReaderConnection { reader ->
                            started.complete(Unit)
                            goOn.await()
                            reader.usePrepared("SELECT count(*) FROM quay_titles") { it.step() to it.getLong(0) }
                        }
                    }
                }
                started.await()
                val before = connections.open.get()
                connections.refuse = true

                val closing = launch(Dispatchers.IO) { store.close() }
                delay(300.milliseconds)
                assertTrue(closing.isActive, "closed while a query had a connection")
                assertEquals(before, connections.open.get(), "connections open while the query runs")

                goOn.complete(Unit)
                assertEquals(true to 0L, query.await())
                withTimeout(10.seconds) { closing.join() }
            }
            assertEquals(0, connections.open.get(), "of ${connections.opened.get()} connections")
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

    /** Set to have SQLite open no more connections to a file, as when the process has no file handles left. */
    @Volatile var refuse = false

    override fun resolveDefaultDatabasePath(dbFilename: String) = real.resolveDefaultDatabasePath(dbFilename)

    override fun openInMemoryConnection() = real.openInMemoryConnection()

    override fun openConnection(path: String, openFlags: Int): SQLiteConnection {
        if (refuse) throw SQLiteException("unable to open database file")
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
