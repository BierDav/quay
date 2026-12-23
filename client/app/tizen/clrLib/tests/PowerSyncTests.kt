import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import com.powersync.db.crud.UpdateType
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import quay.data.db.QuayPowerSyncSchema
import quay.sqlite.NativeSqliteConnection

private val META = Table.localOnly(name = "quay_local_meta", columns = listOf(Column.text("value")))

internal val QUAY_SCHEMA = Schema(QuayPowerSyncSchema.tables + META)

/** Opens the database as the app does, and closes it. */
internal suspend fun withPowerSync(
    dir: String,
    schema: Schema = QUAY_SCHEMA,
    filename: String = "quay_local.db",
    body: suspend (PowerSyncDatabase) -> Unit,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val database = PowerSyncDatabase(DatabaseDriverFactory(dir), schema, filename, scope)
    try {
        body(database)
    } finally {
        // After a timeout too, or its sync would go on during the next tests.
        withContext(NonCancellable) { database.close() }
        scope.cancel()
    }
}

internal suspend fun PowerSyncDatabase.count(table: String): Long? =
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

    test("says that it is not connected and never synced") { dir ->
        withPowerSync(dir) { db ->
            assertEquals(0L, db.count("titles"))
            val status = db.currentStatus
            assertEquals(listOf(false, false, false), listOf(status.connected, status.connecting, status.downloading))
            assertEquals(false, status.hasSynced)
            assertEquals(null, status.asFlow().first().lastSyncedAt)
        }
    }

    test("replaces the database of an app that could not sync yet") { dir ->
        val old = NativeSqliteConnection.open("$dir/quay_local.db", 6)
        listOf(
            "PRAGMA journal_mode = WAL",
            "CREATE TABLE ps_crud(id INTEGER PRIMARY KEY AUTOINCREMENT, tx_id INTEGER, data TEXT)",
            "CREATE TABLE titles(id TEXT NOT NULL PRIMARY KEY, kind TEXT)",
            "INSERT INTO titles VALUES ('old', 'movie')",
            "INSERT INTO ps_crud(tx_id, data) VALUES (1, '{}')",
        ).forEach { sql ->
            val statement = old.prepare(sql)
            statement.step()
            statement.close()
        }
        old.close()
        withPowerSync(dir) { db ->
            assertEquals(0L, db.count("titles"))
            assertEquals(null, db.getNextCrudTransaction())
            db.execute("INSERT INTO people(id, name) VALUES ('a', 'Ann')")
        }
        withPowerSync(dir) { db -> assertEquals(1L, db.count("people"), "a database of the new kind stays") }
    }

    test("groups the queue by transaction, with PATCH and DELETE") { dir ->
        withPowerSync(dir) { db ->
            db.writeTransactionAsync { tx ->
                tx.executeAsync("INSERT INTO people(id, name, tmdb_id) VALUES ('a', 'Ann', 1), ('b', 'Bob', 2)")
                tx.executeAsync("UPDATE people SET name = ?, tmdb_id = NULL WHERE id = ?", listOf("Anna", "a"))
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

    test("the queue outlives the app, and its numbers are never used again") { dir ->
        withPowerSync(dir) { db -> db.execute("INSERT INTO people(id, name) VALUES ('a', 'Ann')") }
        withPowerSync(dir) { db ->
            val first = checkNotNull(db.getNextCrudTransaction())
            assertEquals("a", first.crud.single().id)
            assertEquals(first.transactionId, first.crud.single().transactionId)
            first.complete(null)
            assertEquals(null, db.getNextCrudTransaction())

            // Or a retried upload could be taken for another write.
            db.execute("INSERT INTO people(id, name) VALUES ('b', 'Bob')")
            val second = checkNotNull(db.getNextCrudTransaction())
            assertEquals(true, second.crud.single().clientId > first.crud.single().clientId)
            assertEquals(true, checkNotNull(second.transactionId) > checkNotNull(first.transactionId))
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
