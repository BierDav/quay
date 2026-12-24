package quay.data.db

import app.cash.turbine.test
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.SqlCursor
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import quay.api.QuayApiClient
import quay.data.FakeSyncServer
import quay.data.TEST_PROFILE
import quay.data.model.TitleId
import quay.data.putLibrary
import quay.data.putTitle
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.withStore
import quay.data.withTempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Room's tables hold what PowerSync's rows say, whichever way those change. Compared row by row after each. */
class LocalTablesTest {
    private val now = Instant.parse("2026-12-20T12:00:00Z")

    @Test
    fun `they follow a first sync, single changes, deletes and a full resync`() = withSyncedStore { server, store ->
        store.awaitTitles(12)
        store.assertInStep()

        server.putTitle("film-3", "movie", 500, "Another Name")
        server.putTitle("film-new", "movie", 501, "New Film")
        store.awaitTitles(13)
        store.assertInStep()
        assertEquals("Another Name", store.title("film-3")?.summary?.name?.en)

        server.remove("titles", "film-0")
        server.remove("videos", "film-0-video")
        store.awaitTitles(12)
        store.assertInStep()
        assertNull(store.title("film-0"))

        server.remove("titles", "film-1")
        server.restart()
        store.awaitTitles(11)
        store.assertInStep()
        assertEquals(1, store.title("film-2")?.summary?.availableCount)
        assertEquals(6, store.title("show-0")?.summary?.slotCount)
    }

    @Test
    fun `a first sync that breaks off before its end leaves nothing behind, and the next one fills them`() =
        withTempDir { dir ->
            val server = FakeSyncServer().apply { putLibrary(films = 10, shows = 2) }
            withStore(dir) { store ->
                store.powerSync.execute(
                    "CREATE TRIGGER killed AFTER INSERT ON ps_sync_state BEGIN SELECT RAISE(ABORT, 'killed'); END",
                )
            }
            withSyncedStore(dir, server) { store ->
                withTimeout(20.seconds) { store.powerSync.currentStatus.asFlow().first { it.downloadError != null } }
                assertEquals(listOf(listOf("0")), store.powerSync.rows("SELECT count(*) FROM ps_data__titles"))
                assertEquals(listOf(listOf("0")), store.powerSync.rows("SELECT count(*) FROM quay_titles"))

                store.powerSync.execute("DROP TRIGGER killed")
                store.awaitTitles(12)
                store.assertInStep()
            }
            server.close()
        }

    @Test
    fun `progress saved before the first sync shows at once, and stays`() = withTempDir { dir ->
        val server = FakeSyncServer().apply { putLibrary(films = 10, shows = 2) }
        val saved = withStore(dir) { store ->
            OfflineFirstProgressRepository(store.session.database)
                .saveProgress(TEST_PROFILE, TitleId("film-2"), null, 60.0, 6_000.0, false, now)
                .also { assertEquals(it, store.progress().single().id) }
        }
        server.put(
            "progress",
            saved,
            "profile_id" to TEST_PROFILE.value,
            "title_id" to "film-2",
            "position_seconds" to 60.0,
            "duration_seconds" to 6_000.0,
            "watched" to false,
            "updated_at" to "2026-12-20 12:00:00+00",
        )
        withSyncedStore(dir, server) { store ->
            store.awaitTitles(12)
            store.assertInStep()
            assertEquals(saved, store.progress().single().id)
        }
        server.close()
    }

    /**
     * A new profile's first progress and watchlist entry come from another device, long after its first sync left
     * those tables empty. Only the trigger on `ps_sync_state` copies them, so this fails should a later PowerSync no
     * longer write that table last, or update its row where it now replaces it.
     */
    @Test
    fun `the first row of a table comes with a later sync than the first`() = withSyncedStore { server, store ->
        store.awaitTitles(12)
        val database = store.session.database
        database.watch { progress().ofProfile(TEST_PROFILE) }.test {
            assertEquals(emptyList(), awaitItem())
            server.put(
                "progress",
                "slot",
                "profile_id" to TEST_PROFILE.value,
                "title_id" to "film-2",
                "position_seconds" to 60.0,
                "watched" to false,
                "updated_at" to "2026-12-20 12:00:00+00",
            )
            assertEquals("slot", awaitItem().single().id)
        }
        database.watch { preferences().ofProfile(TEST_PROFILE) }.test {
            assertEquals(emptyList(), awaitItem())
            server.put(
                "title_preferences",
                "preference",
                "profile_id" to TEST_PROFILE.value,
                "title_id" to "film-2",
                "watchlisted" to true,
                "updated_at" to "2026-12-20 12:00:00+00",
            )
            assertEquals(TitleId("film-2"), awaitItem().single().titleId)
        }
        store.assertInStep()
    }

    @Test
    fun `they follow a sync that replaces every row of a table`() = withSyncedStore { server, store ->
        store.awaitTitles(12)
        store.setPaused(true)
        repeat(10) { server.remove("titles", "film-$it") }
        repeat(2) { server.remove("titles", "show-$it") }
        listOf("a-film", "g-film", "z-film").forEach { server.putTitle(it, "movie", 700, "Film $it") }
        store.setPaused(false)
        store.awaitTitles(3)
        store.assertInStep()
    }

    @Test
    fun `they follow a sign-out that clears the database`() = withSyncedStore { _, store ->
        store.awaitTitles(12)
        store.disconnect()
        store.powerSync.disconnectAndClear()
        store.assertInStep()
        assertTrue(store.session.database.watch { titles().newest(1) }.first().isEmpty())
    }

    @Test
    fun `they follow a local write, and the server refusing it`() =
        withSyncedStore(uploads = HttpStatusCode.UnprocessableEntity) { _, store ->
            store.awaitTitles(12)
            store.setPaused(true)
            val saved = OfflineFirstProgressRepository(store.session.database)
                .saveProgress(TEST_PROFILE, TitleId("film-2"), null, 60.0, 6_000.0, false, now)
            store.assertInStep()
            assertEquals(saved, store.progress().single().id)

            store.setPaused(false)
            withTimeout(10.seconds) {
                store.session.database.watch { progress().ofProfile(TEST_PROFILE) }.first { it.isEmpty() }
            }
            store.assertInStep()
        }

    @Test
    fun `a sync batch reaches the screens once`() = withSyncedStore { server, store ->
        store.awaitTitles(12)
        store.session.database.watch { titles().newest(100) }.test {
            assertEquals(12, awaitItem().size)
            repeat(50) { server.putTitle("batch-$it", "movie", 600 + it, "Batch $it") }
            assertEquals(62, awaitItem().size)
            expectNoEvents()
        }
    }

    @Test
    fun `they are filled again when a trigger or a table of PowerSync's went missing`() = withTempDir { dir ->
        val server = FakeSyncServer().apply { putLibrary(films = 10, shows = 2) }
        withSyncedStore(dir, server) { store ->
            store.awaitTitles(12)
            store.disconnect()
            // What a version without Room could do: create a table anew, and write to it.
            store.powerSync.execute("DROP TRIGGER quay_titles_follows_update")
            store.powerSync.execute("UPDATE titles SET year = 1901 WHERE id = 'film-2'")
        }
        server.close()
        // Without syncing: that drops a change to a title, which the app never makes, and brings the server's year back.
        withStore(dir) { store ->
            store.assertInStep()
            assertEquals(1901, store.title("film-2")?.summary?.year)
        }
    }

    @Test
    fun `a sync logs none of the rows it brings`() {
        val log = ByteArrayOutputStream()
        val stdout = System.out
        System.setOut(PrintStream(log, true))
        try {
            withSyncedStore { _, store -> store.awaitTitles(12) }
        } finally {
            System.setOut(stdout)
        }
        assertFalse("Film Number" in log.toString(), log.toString().take(2_000))
    }

    @Test
    fun `no query writes to them, which would reach neither PowerSync's rows nor the server`() {
        val daos = File("src/commonMain/kotlin/quay/data/db").listFiles { file -> file.name.endsWith("Dao.kt") }!!
        assertEquals(6, daos.size)
        val writes = Regex("@(Insert|Update|Delete|Upsert|RawQuery)|\\b(INSERT|UPDATE|DELETE|REPLACE)\\b")
        for (dao in daos) assertNull(writes.find(dao.readText())?.value, dao.name)
    }

    private fun withSyncedStore(
        uploads: HttpStatusCode = HttpStatusCode.NoContent,
        block: suspend (FakeSyncServer, ProfileSyncStore) -> Unit,
    ) = withTempDir { dir ->
        val server = FakeSyncServer().apply { putLibrary(films = 10, shows = 2) }
        withSyncedStore(dir, server, uploads) { block(server, it) }
        server.close()
    }

    private suspend fun withSyncedStore(
        dir: Path,
        server: FakeSyncServer,
        uploads: HttpStatusCode = HttpStatusCode.NoContent,
        block: suspend (ProfileSyncStore) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val api = QuayApiClient("https://quay.example.test", { "secret" }, MockEngine { respond("", uploads) })
        val store = ProfileSyncStore.open(
            profileId = TEST_PROFILE,
            connectionFactory = DatabaseDriverFactory(),
            apiClient = api,
            syncEndpointProvider = { PowerSyncCredentials("https://sync.example.test", "jwt") },
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )
        try {
            store.connect(server.options)
            block(store)
        } finally {
            store.close()
            scope.cancel()
            api.close()
        }
    }

    private suspend fun ProfileSyncStore.awaitTitles(count: Int) = withTimeout(20.seconds) {
        session.database.watch { titles().newest(1_000) }.first { it.size == count }
    }

    private suspend fun ProfileSyncStore.title(id: String) =
        session.database.watch { titles().detail(TitleId(id)) }.first()

    private suspend fun ProfileSyncStore.progress() =
        session.database.watch { progress().ofProfile(TEST_PROFILE) }.first()
}

/** Compares every Room table with the rows it follows. */
internal suspend fun ProfileSyncStore.assertInStep() = QuayLocalTables.forEach { table ->
    assertEquals(powerSync.rows("${table.rows} ORDER BY id"), powerSync.rows("SELECT * FROM ${table.name} ORDER BY id"))
}

internal suspend fun PowerSyncDatabase.rows(sql: String): List<List<String?>> =
    getAll(sql) { row: SqlCursor -> List(row.columnCount) { row.getString(it) } }
