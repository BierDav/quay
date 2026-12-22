import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import com.powersync.LocalPowerSyncDatabase
import com.powersync.PowerSyncDatabase
import com.powersync.db.crud.UpdateType
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import quay.data.db.QuayPowerSyncSchema
import quay.data.db.createQuayDatabase
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.model.progressSlotId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.rejectTransactions
import quay.sqlite.SqliteDriver
import kotlin.time.Instant

private val META = Table.localOnly(name = "quay_local_meta", columns = listOf(Column.text("value")))
private val PROFILE = ProfileId("01950000-0000-7000-8000-000000000002")
private val TITLE = TitleId("01950000-0000-7000-8000-000000000001")

private suspend fun withPowerSync(
    dir: String,
    schema: Schema = Schema(QuayPowerSyncSchema.tables + META),
    body: suspend (LocalPowerSyncDatabase) -> Unit,
) {
    val database = LocalPowerSyncDatabase("$dir/quay_local.db", schema)
    try {
        body(database)
    } finally {
        database.close()
    }
}

private fun LocalPowerSyncDatabase.quay() = createQuayDatabase(SqliteDriver(sqlite).rejectTransactions())

private suspend fun PowerSyncDatabase.count(table: String): Long? =
    getOptional("SELECT count(*) FROM $table") { it.getLong(0) ?: 0L }

@Suppress("LongMethod") // One test after the other.
internal fun powerSyncTests() {
    test("keeps local metadata across a restart, outside the upload queue") { dir ->
        withPowerSync(dir) { db ->
            db.writeTransactionAsync { tx ->
                assertEquals(null, tx.getOptionalAsync("SELECT value FROM quay_local_meta WHERE id = ?", listOf("k")) { it.getString(0).orEmpty() })
                tx.executeAsync("INSERT INTO quay_local_meta (id, value) VALUES (?, ?)", listOf("k", "v"))
            }
        }
        withPowerSync(dir) { db ->
            assertEquals("v", db.getOptional("SELECT value FROM quay_local_meta WHERE id = ?", listOf("k")) { it.getString(0).orEmpty() })
            assertEquals(null, db.getNextCrudTransaction())
        }
    }

    test("progress saves queue whole-row PUTs that keep the known duration", DotKtBugs.X64_TYPESPEC) { dir ->
        val first = Instant.parse("2026-12-13T04:00:00Z")
        val second = Instant.parse("2026-12-13T04:05:00Z")
        val slot = progressSlotId(PROFILE, TITLE, null)
        withPowerSync(dir) { db ->
            val progress = OfflineFirstProgressRepository(db.quay())
            assertEquals(slot, progress.saveProgress(PROFILE, TITLE, null, 305.5, 2700.0, false, first))
            assertEquals(slot, progress.saveProgress(PROFILE, TITLE, null, 0.0, null, false, second))
            val saved = progress.watchProfileProgress(PROFILE).first().single()
            assertEquals(0.0, saved.positionSeconds)
            assertEquals(2700.0, saved.durationSeconds)
            assertEquals(second, saved.updatedAt)
        }
        // The queue outlives the app.
        withPowerSync(dir) { db ->
            val put = checkNotNull(db.getNextCrudTransaction())
            val entry = put.crud.single()
            assertEquals(UpdateType.PUT, entry.op)
            assertEquals("PUT", entry.op.name)
            assertEquals("progress", entry.table)
            assertEquals(slot, entry.id)
            assertEquals(put.transactionId, entry.transactionId)
            val data = checkNotNull(entry.opData).jsonValues
            assertEquals("305.5", data.getValue("position_seconds").jsonPrimitive.content)
            assertEquals("2700.0", data.getValue("duration_seconds").jsonPrimitive.content)
            assertEquals("0", data.getValue("watched").jsonPrimitive.content)
            assertEquals(first.toString(), data.getValue("duration_updated_at").jsonPrimitive.content)
            assertEquals(null, data["episode_id"], "null columns are left out")
            assertEquals(null, data["id"])
            put.complete(null)

            val reset = checkNotNull(db.getNextCrudTransaction())
            val resetData = checkNotNull(reset.crud.single().opData).jsonValues
            assertEquals("0.0", resetData.getValue("position_seconds").jsonPrimitive.content)
            assertEquals("2700.0", resetData.getValue("duration_seconds").jsonPrimitive.content)
            assertEquals(first.toString(), resetData.getValue("created_at").jsonPrimitive.content)
            reset.complete(null)
            assertEquals(null, db.getNextCrudTransaction())

            // Numbers are never used again, or a retried upload could be taken for another write.
            db.execute("INSERT INTO people(id, name) VALUES ('p', 'x')")
            val next = checkNotNull(db.getNextCrudTransaction())
            assertEquals(true, next.crud.single().clientId > reset.crud.single().clientId)
            assertEquals(true, checkNotNull(next.transactionId) > checkNotNull(reset.transactionId))
        }
    }

    test("says that it is not connected and never synced") { dir ->
        val database = LocalPowerSyncDatabase("$dir/quay.db", Schema(listOf()))
        try {
            val status = database.currentStatus
            assertEquals(listOf(false, false, false), listOf(status.connected, status.connecting, status.downloading))
            assertEquals(false, status.hasSynced)
            assertEquals(null, status.asFlow().first().lastSyncedAt)
        } finally {
            database.close()
        }
    }

    test("groups the queue by transaction, with PATCH and DELETE") { dir ->
        withPowerSync(dir) { db ->
            db.writeTransactionAsync { tx ->
                tx.executeAsync("INSERT INTO people(id, name, tmdb_id) VALUES ('a', 'Ann', 1), ('b', 'Bob', 2)")
                assertEquals(1L, tx.executeAsync("UPDATE people SET name = ?, tmdb_id = NULL WHERE id = ?", listOf("Anna", "a")))
            }
            db.execute("DELETE FROM people WHERE id = 'b'")

            val first = checkNotNull(db.getNextCrudTransaction())
            assertEquals(listOf(UpdateType.PUT, UpdateType.PUT, UpdateType.PATCH), first.crud.map { it.op })
            assertEquals(1, first.crud.map { it.transactionId }.toSet().size)
            val patch = checkNotNull(first.crud.last().opData).jsonValues
            assertEquals(setOf("name", "tmdb_id"), patch.keys)
            assertEquals(JsonPrimitive("Anna"), patch["name"])
            assertEquals(JsonNull, patch["tmdb_id"])
            first.complete(null)

            val second = checkNotNull(db.getNextCrudTransaction()).crud.single()
            assertEquals(UpdateType.DELETE, second.op)
            assertEquals("b", second.id)
            assertEquals(null, second.opData)
        }
    }

    test("a failed transaction leaves neither rows nor queue entries") { dir ->
        withPowerSync(dir) { db ->
            val failure = assertFails {
                db.writeTransactionAsync { tx ->
                    tx.executeAsync("INSERT INTO people(id, name) VALUES ('a', 'Ann')")
                    error("boom")
                }
            }
            assertEquals("boom", failure.message)
            assertEquals(0L, db.count("people"))
            assertEquals(null, db.getNextCrudTransaction())
        }
    }

    test("SQLDelight flows see writes made through PowerSync", DotKtBugs.X64_TYPESPEC) { dir ->
        withPowerSync(dir) { db ->
            val library = OfflineFirstLibraryRepository(db.quay())
            coroutineScope {
                val seen = Channel<List<String>>(Channel.UNLIMITED)
                val collector = launch(Dispatchers.Default) {
                    library.watchLibrary().collect { titles -> seen.send(titles.map { it.originalTitle }) }
                }
                assertEquals(emptyList(), seen.receive())
                insertTitle("t1") { db.execute(it) }
                assertEquals(listOf("Grüße 🎬"), seen.receive())
                collector.cancelAndJoin()
            }
        }
    }

    test("refuses SQLDelight transactions, as Quay's stores do everywhere") { dir ->
        withPowerSync(dir) { db ->
            assertEquals(true, assertFails { db.quay().transaction { } } is UnsupportedOperationException)
        }
    }

    test("progress saves alongside screen queries", DotKtBugs.X64_TYPESPEC) { dir ->
        withPowerSync(dir) { db ->
            val database = db.quay()
            val now = Instant.parse("2026-12-17T08:00:00Z")
            coroutineScope {
                (0 until 8).map { worker ->
                    async(Dispatchers.Default) {
                        repeat(40) { step ->
                            if (worker % 2 == 0) {
                                val duration = if (worker == 0) 5_400.0 else null
                                OfflineFirstProgressRepository(database)
                                    .saveProgress(PROFILE, TITLE, null, step.toDouble(), duration, false, now)
                            } else {
                                database.titlesQueries.selectPlayableVideos(TITLE.value).awaitAsList()
                                database.titlesQueries.selectShowEpisodes(TITLE.value).awaitAsList()
                            }
                        }
                    }
                }.awaitAll()
            }
            val slot = database.progressQueries.selectSlot(PROFILE.value, TITLE.value, null).awaitAsOneOrNull()
            assertEquals(39.0, slot?.position_seconds)
            assertEquals(5_400.0, slot?.duration_seconds)
            assertEquals(160L, db.count("ps_crud"))
        }
    }

    test("adds the columns of a newer schema to an existing database") { dir ->
        fun schema(vararg columns: Column) = Schema(Table(name = "people", columns = columns.toList()))
        withPowerSync(dir, schema(Column.text("name"))) { it.execute("INSERT INTO people(id, name) VALUES ('a', 'Ann')") }
        withPowerSync(dir, schema(Column.text("name"), Column.integer("age"))) { db ->
            db.execute("UPDATE people SET age = 40 WHERE id = 'a'")
            assertEquals("Ann 40", db.getOptional("SELECT name, age FROM people") { "${it.getString(0)} ${it.getLong(1)}" })
            assertEquals(2L, db.count("ps_crud"))
        }
    }
}
