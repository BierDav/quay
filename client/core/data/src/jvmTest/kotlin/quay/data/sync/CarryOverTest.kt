package quay.data.sync

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import com.powersync.DatabaseDriverFactory
import com.powersync.PersistentConnectionFactory
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import quay.data.TEST_PROFILE
import quay.data.db.QuayLocalTables
import quay.data.db.assertInStep
import quay.data.db.rows
import quay.data.model.EpisodeId
import quay.data.model.TitleId
import quay.data.model.VideoStorage
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.withStore
import quay.data.withTempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.measureTime

/**
 * Databases of v0.1.337, the last version before Room, go on working after the update, and in that version again after
 * going back to it.
 *
 * `quay-v0.1.337.zip` is one such database with made-up data, written by that version's own code: a library of six
 * films and two shows synced from a fake server, then three progress saves made offline. It was copied while the app
 * ran, so it is as a killed app leaves it: the last writes are only in the WAL.
 */
class CarryOverTest {
    private val film = TitleId("film-0")
    private val now = Instant.parse("2026-12-22T10:00:00Z")

    @Test
    fun `an update keeps the queued writes, the queue id and everything synced`() = withReleasedDatabase { dir ->
        val before = contentsOf(dir)
        assertEquals(3, before.getValue("ps_crud").size)

        withStore(dir) { store ->
            assertEquals(before, store.powerSync.contents())
            assertEquals(QUEUE_ID, store.queueId)
            store.assertInStep()

            val database = store.session.database
            assertEquals(8, database.watch { titles().newest(100) }.first().size)
            assertEquals(6, database.read { titles().episodes(TitleId("show-0")) }.count { it.videoId != null })
            assertFalse(store.autoplayNext.enabled.first())
            assertFalse(store.skipTools.enabled.first(), "a profile synced before the server had the setting")
            val progress = database.watch { progress().ofProfile(TEST_PROFILE) }.first()
            assertEquals(
                listOf("show-0-s1e2" to 90.0, "show-0-s1e1" to 2500.0, null to 1830.5),
                progress.map { it.episodeId?.value to it.positionSeconds },
            )
            assertEquals(listOf(2520.0, 2520.0, 6000.0), progress.map { it.durationSeconds })
        }
    }

    @Test
    fun `an update reads what the released version synced without knowing it`() = withReleasedDatabase { dir ->
        // PowerSync keeps a row as the server sent it, here with what v0.1.337 has no column for or doesn't read.
        withoutRoom(dir) { released ->
            released.execute(
                "UPDATE ps_data__videos SET data = json_set(data, '$.storage', ?) WHERE id = 'film-1-video'",
                listOf("""{"video":4000,"stereo":20}"""),
            )
            released.execute("UPDATE ps_data__profiles SET data = json_set(data, '$.skip_tools', 1)")
        }

        withStore(dir) { store ->
            store.assertInStep()
            assertTrue(store.skipTools.enabled.first())
            assertFalse(store.autoplayNext.enabled.first(), "as before")
            suspend fun sizes(title: String) =
                store.session.database.watch { titles().storedVideos(TitleId(title)) }.first().map { it.storage }
            assertEquals(listOf(VideoStorage(video = 4000, stereo = 20)), sizes("film-1"))
            assertEquals(listOf(null), sizes("film-0"), "a video synced before the server had sizes")
        }
    }

    @Test
    fun `an update killed at any statement starts over and loses nothing`() = withReleasedDatabase { released ->
        val before = contentsOf(released)
        val statements = withCopyOf(released) { dir ->
            DyingConnections(Int.MAX_VALUE).also { factory -> openUntilKilled(dir, factory) }.ran
        }
        assertTrue(statements > 50, "opening ran $statements statements")

        for (lastStatement in 0..statements) {
            withCopyOf(released) { dir ->
                openUntilKilled(dir, DyingConnections(lastStatement))
                withStore(dir) { store ->
                    assertEquals(before, store.powerSync.contents(), "killed after $lastStatement statements")
                    assertEquals(QUEUE_ID, store.queueId)
                    store.assertInStep()
                }
            }
        }
    }

    @Test
    fun `two starts at once on one database both find it whole`() = withReleasedDatabase { dir ->
        val before = contentsOf(dir)
        List(2) {
            async(Dispatchers.IO) {
                withStore(dir) { store ->
                    assertEquals(before, store.powerSync.contents())
                    store.assertInStep()
                }
            }
        }.awaitAll()
    }

    @Test
    fun `the version before Room reads and queues on, and so does this one after it`() = withReleasedDatabase { dir ->
        val queued = withStore(dir) { store ->
            OfflineFirstProgressRepository(store.session.database)
                .saveProgress(TEST_PROFILE, film, null, 2000.0, null, false, now)
            store.powerSync.contents().getValue("ps_crud")
        }
        assertEquals(4, queued.size)

        withoutRoom(dir) { released ->
            assertEquals(queued, released.contents().getValue("ps_crud"))
            assertEquals(8L, released.get("SELECT count(*) FROM titles") { it.getLong(0)!! })
            assertEquals(2000.0, released.position())
            released.execute(
                "INSERT OR REPLACE INTO progress (id, profile_id, title_id, position_seconds, watched, updated_at) " +
                    "SELECT id, profile_id, title_id, 2400.0, 0, '2026-12-22T11:00:00Z' FROM progress " +
                    "WHERE title_id = 'film-0'",
            )
            released.execute("DELETE FROM ps_data__titles WHERE id = 'film-5'")
        }

        withStore(dir) { store ->
            assertEquals(queued, store.powerSync.contents().getValue("ps_crud").take(4))
            assertEquals(5, store.powerSync.contents().getValue("ps_crud").size)
            store.assertInStep()
            val database = store.session.database
            assertEquals(2400.0, database.read { progress().slot(TEST_PROFILE, film, null) }?.positionSeconds)
            assertEquals(7, database.watch { titles().newest(100) }.first().size)
        }
    }

    @Test
    fun `going back from a later version with other Room tables keeps everything`() = withReleasedDatabase { dir ->
        val before = withStore(dir) { store ->
            // What a later version may leave: a table with one more column, and the trigger that fills it.
            val upsert = store.powerSync.get(
                "SELECT sql FROM sqlite_master WHERE name = 'quay_titles_follows_insert'",
            ) { it.getString(0)!! }
            store.powerSync.execute("ALTER TABLE quay_titles ADD COLUMN mood TEXT")
            store.powerSync.execute("DROP TRIGGER quay_titles_follows_insert")
            store.powerSync.execute(upsert.replaceFirst("(id,", "(mood, id,").replaceFirst("(new.id,", "('', new.id,"))
            // And a table this version doesn't sync, whose rows PowerSync therefore drops, with what copies them.
            store.powerSync.execute("CREATE TABLE ps_data__moods (id TEXT PRIMARY KEY, data TEXT)")
            store.powerSync.execute("CREATE TABLE quay_moods (id TEXT PRIMARY KEY)")
            store.powerSync.execute(
                "CREATE TRIGGER quay_moods_follows_sync AFTER INSERT ON ps_sync_state " +
                    "WHEN NOT EXISTS (SELECT 1 FROM quay_moods) " +
                    "BEGIN INSERT INTO quay_moods SELECT id FROM ps_data__moods; END",
            )
            store.powerSync.execute("UPDATE room_master_table SET identity_hash = 'later'")
            store.powerSync.execute("PRAGMA user_version = 9")
            store.powerSync.contents() - "ps_data__moods"
        }
        withStore(dir) { store ->
            assertEquals(before, store.powerSync.contents())
            store.assertInStep()
            // As the end of a sync does.
            store.powerSync.execute("INSERT OR REPLACE INTO ps_sync_state VALUES (1, 1798200000)")
            store.powerSync.execute(
                "INSERT INTO titles (id, kind, original_title) VALUES ('t', 'movie', 'Still syncs')",
            )
            store.assertInStep()
        }
    }

    @Test
    fun `a slot saved here is queued exactly as the released version queues it`() = withReleasedDatabase { dir ->
        suspend fun PowerSyncDatabase.lastQueued() =
            getAll("SELECT data FROM ps_crud ORDER BY id DESC LIMIT 2") { it.getString(0)!! }

        // The statement v0.1.337 saves a slot with, on the same rows with the same values.
        val released = withCopyOf(dir) { copy ->
            withoutRoom(copy) { database ->
                for ((id, title, episode) in slots) {
                    database.execute(
                        RELEASED_SAVE,
                        listOf(id, TEST_PROFILE.value, title, episode, 61.5, null, null, now.toString()) +
                            listOf(false, now.toString(), now.toString(), id),
                    )
                }
                database.lastQueued()
            }
        }
        val room = withStore(dir) { store ->
            val progress = OfflineFirstProgressRepository(store.session.database)
            for ((id, title, episode) in slots) {
                val saved = progress.saveProgress(
                    TEST_PROFILE,
                    TitleId(title),
                    episode?.let(::EpisodeId),
                    61.5,
                    null,
                    false,
                    now,
                )
                assertEquals(id, saved)
            }
            store.powerSync.lastQueued()
        }
        assertEquals(2, room.size)
        assertEquals(released, room)
    }

    /**
     * Tries the update on a database of one's own, best with the app closed:
     *
     * `QUAY_DATABASE=<file> ./gradlew :core:data:jvmTest --tests '*CarryOverTest*' --rerun`
     * `cat core/data/build/carry-over.txt`
     *
     * It works on a copy, which it deletes, and reports counts only, never what is in the rows.
     */
    @Test
    fun `a database of one's own is carried over`() = withTempDir { dir ->
        val original = Path.of(System.getenv("QUAY_DATABASE") ?: return@withTempDir)
        val name = profileDatabaseFilename(TEST_PROFILE)
        for (suffix in listOf("", "-wal")) {
            val file = original.resolveSibling(original.fileName.toString() + suffix)
            if (Files.exists(file)) Files.copy(file, dir.resolve(name + suffix))
        }
        val (before, queueId) = withoutRoom(dir) { it.contents() to it.queueId() }
        val report = StringBuilder()
        var same = true
        val took = measureTime {
            withStore(dir) { store ->
                val after = store.powerSync.contents()
                for (table in before.keys + after.keys) {
                    val kept = before[table].orEmpty() == after[table].orEmpty()
                    same = same && kept
                    report.appendLine(
                        "$table: ${before[table]?.size} rows before, ${after[table]?.size} after, same: $kept",
                    )
                }
                for (table in QuayLocalTables) {
                    val wanted = store.powerSync.rows("${table.rows} ORDER BY id")
                    val held = store.powerSync.rows("SELECT * FROM ${table.name} ORDER BY id")
                    same = same && wanted == held
                    report.appendLine("${table.name}: ${held.size} rows, in step: ${wanted == held}")
                }
                same = same && queueId == store.queueId
                report.appendLine(
                    "queued writes: ${after["ps_crud"]?.size}, queue id kept: ${queueId == store.queueId}",
                )
            }
        }
        report.appendLine("everything kept: $same, checked in ${took.inWholeMilliseconds} ms")
        println(report)
        Files.writeString(Path.of("build/carry-over.txt"), report)
        assertTrue(same, "see build/carry-over.txt")
    }

    /** A slot with a known duration, and one saved for the first time. */
    private val slots = listOf(
        Triple(progressId("film-0", null), "film-0", null),
        Triple(progressId("show-1", "show-1-s1e1"), "show-1", "show-1-s1e1"),
    )

    private fun progressId(title: String, episode: String?) =
        quay.data.model.progressSlotId(TEST_PROFILE, TitleId(title), episode?.let(::EpisodeId))

    private fun withReleasedDatabase(block: suspend CoroutineScope.(Path) -> Unit) = withTempDir { dir ->
        ZipInputStream(checkNotNull(javaClass.getResourceAsStream("/quay-v0.1.337.zip"))).use { zip ->
            generateSequence { zip.nextEntry }.forEach { Files.copy(zip, dir.resolve(it.name)) }
        }
        block(dir)
    }

    private suspend fun <T> withCopyOf(released: Path, block: suspend (Path) -> T): T {
        val dir = Files.createTempDirectory("quay-copy-")
        try {
            Files.list(released).use { files -> files.forEach { Files.copy(it, dir.resolve(it.fileName)) } }
            return block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** What v0.1.337 finds in [released]. Looks at a copy: opening it would write the WAL into the database. */
    private suspend fun contentsOf(released: Path) = withCopyOf(released) { dir -> withoutRoom(dir) { it.contents() } }

    /** Opens the database as v0.1.337 does: with the same PowerSync, its tables and settings, and without Room. */
    private suspend fun <T> withoutRoom(dir: Path, block: suspend (PowerSyncDatabase) -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val database = PowerSyncDatabase(
            factory = DatabaseDriverFactory(),
            schema = Schema(ReleasedPowerSyncSchema.tables + QuayLocalMetadataTable),
            dbFilename = profileDatabaseFilename(TEST_PROFILE),
            scope = scope,
            dbDirectory = dir.toString(),
        )
        try {
            return block(database)
        } finally {
            database.close()
            scope.cancel()
        }
    }

    private suspend fun openUntilKilled(dir: Path, factory: DyingConnections) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            ProfileSyncStore.openLocal(
                profileId = TEST_PROFILE,
                connectionFactory = factory,
                scope = scope,
                options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
            ).close()
        } catch (_: Exception) {
            // Killed. Nothing ran on the database since, and its connections close as the process ends.
        } finally {
            factory.killed()
            scope.cancel()
        }
    }

    private suspend fun PowerSyncDatabase.position(): Double =
        get("SELECT position_seconds FROM progress WHERE title_id = 'film-0'") { it.getDouble(0)!! }

    private suspend fun PowerSyncDatabase.queueId(): String =
        get("SELECT value FROM quay_local_meta") { it.getString(0)!! }

    /** Every row of PowerSync's tables: what is synced, what is queued and what only this device knows. */
    private suspend fun PowerSyncDatabase.contents(): Map<String, List<List<String?>>> {
        val tables = getAll(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND (name LIKE 'ps_data%' OR name IN " +
                "('ps_crud', 'ps_oplog', 'ps_buckets', 'ps_updated_rows', 'ps_untyped')) ORDER BY name",
        ) { it.getString(0)!! }
        return tables.associateWith { rows("SELECT * FROM $it ORDER BY 1, 2") }
    }

    private companion object {
        const val QUEUE_ID = "f423d745-ef83-4804-80dc-acde2be8a761"

        /** `saveSlot` in v0.1.337's Progress.sq, as SQLDelight numbered its parameters. */
        const val RELEASED_SAVE = """
            INSERT OR REPLACE INTO progress (
                id, profile_id, title_id, episode_id, position_seconds, duration_seconds, duration_updated_at,
                watched, created_at, updated_at
            )
            SELECT ?, ?, ?, ?, ?, coalesce(?, existing.duration_seconds),
                CASE
                    WHEN ? IS NOT NULL THEN ?
                    WHEN existing.duration_seconds IS NOT NULL
                        THEN coalesce(existing.duration_updated_at, existing.updated_at)
                END,
                ?, coalesce(existing.created_at, ?), ?
            FROM (SELECT 1) AS slot
            LEFT JOIN progress AS existing ON existing.id = ?"""
    }
}

/** Connections of a process that dies after [statements] statements: what it had not committed by then is lost. */
private class DyingConnections(private val statements: Int) : PersistentConnectionFactory {
    private val real = DatabaseDriverFactory()
    private val opened = mutableListOf<SQLiteConnection>()
    private val count = AtomicInteger()
    val ran: Int get() = count.get()

    override fun resolveDefaultDatabasePath(dbFilename: String) = real.resolveDefaultDatabasePath(dbFilename)

    override fun openInMemoryConnection() = real.openInMemoryConnection()

    override fun openConnection(path: String, openFlags: Int): SQLiteConnection {
        val connection = real.openConnection(path, openFlags)
        synchronized(opened) { opened += connection }
        return object : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                val statement = connection.prepare(sql)
                return object : SQLiteStatement by statement {
                    override fun step(): Boolean {
                        if (count.getAndIncrement() >= statements && !sql.startsWith("ROLLBACK")) {
                            throw SQLiteException("The process is gone")
                        }
                        return statement.step()
                    }
                }
            }

            // The process's end closes it, see [killed].
            override fun close() = Unit
        }
    }

    fun killed() = synchronized(opened) { opened.forEach { it.close() } }
}
