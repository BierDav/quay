package quay.data.sync

import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import com.powersync.db.driver.SQLiteConnectionLease
import com.powersync.db.driver.SQLiteConnectionPool
import com.powersync.db.driver.SingleConnectionPool
import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import com.powersync.utils.generateLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse

/** PowerSync on a connection that, as in its web driver, drops what a statement did once its coroutine is cancelled. */
class FinishingLeaseTest {
    private val connection = DatabaseDriverFactory().openInMemoryConnection()
    private val worker = WorkerPool(SingleConnectionPool(connection))

    @Test
    fun `a transaction cancelled while it begins does not stay open`() = withPowerSync { powerSync ->
        powerSync.execute("INSERT INTO progress (id, title) VALUES ('1', 'before')")

        val begins = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        worker.whileBeginning = {
            begins.complete(Unit)
            answer.await()
        }
        val cancelled = launch { powerSync.writeTransactionAsync { } }
        begins.await()
        worker.whileBeginning = {}
        cancelled.cancel()
        answer.complete(Unit)
        cancelled.join()

        // Outside a transaction this is stored at once, and inside a forgotten one it never is.
        connection.execSQL("INSERT INTO progress (id, title) VALUES ('2', 'after')")
        assertFalse(connection.inTransaction())
        powerSync.writeTransactionAsync {
            it.executeAsync("UPDATE progress SET title = 'changed' WHERE id = '2'", null)
        }
        assertEquals(listOf("before", "changed"), powerSync.titles())
    }

    @Test
    fun `what another tab left unfinished takes no later write with it`() = withPowerSync { powerSync ->
        val leave = {
            connection.execSQL("BEGIN")
            connection.execSQL("INSERT INTO progress (id, title) VALUES ('0', 'unfinished')")
        }
        leave()
        worker.write { lease ->
            lease.usePreparedAsync("INSERT INTO progress (id, title) VALUES (?, 'single')") {
                it.bindText(1, "1")
                it.step()
            }
        }
        assertFalse(connection.inTransaction())

        leave()
        powerSync.writeTransactionAsync {
            it.executeAsync("INSERT INTO progress (id, title) VALUES ('2', 'transaction')", null)
        }
        assertFalse(connection.inTransaction())

        leave()
        val read = worker.read { lease ->
            lease.usePreparedAsync("SELECT count(*) FROM progress") {
                it.step()
                it.getLong(0)
            }
        }
        assertEquals(2, read)

        // Fails at first, for the row in there with the same id.
        leave()
        worker.write { it.execSQL("INSERT INTO progress (id, title) VALUES ('0', 'same id')") }
        assertFalse(connection.inTransaction())
        assertEquals(listOf("same id", "single", "transaction"), powerSync.titles())
    }

    @Test
    fun `a statement that fails is not run again`() = withPowerSync { powerSync ->
        assertFails { worker.write { it.execSQL("INSERT INTO nowhere VALUES (1)") } }
        // Nested, so refused, but by the transaction of its own.
        powerSync.writeTransactionAsync { assertFails { it.executeAsync("BEGIN", null) } }
        assertEquals(1, worker.ran.count { "nowhere" in it })
        assertFalse(connection.inTransaction())
    }

    private fun withPowerSync(test: suspend CoroutineScope.(PowerSyncDatabase) -> Unit) = runBlocking {
        val powerSync = PowerSyncDatabase.opened(
            pool = worker,
            scope = this,
            schema = Schema(Table("progress", listOf(Column.text("title")))),
            identifier = "finishing-lease",
            logger = generateLogger(null),
        )
        powerSync.getAll("SELECT 1") { }
        test(powerSync)
        powerSync.close()
    }

    private suspend fun PowerSyncDatabase.titles() =
        getAll("SELECT title FROM progress ORDER BY id") { it.getString(0)!! }

    private class WorkerPool(private val pool: SQLiteConnectionPool) : SQLiteConnectionPool by pool {
        var whileBeginning: suspend () -> Unit = {}
        val ran = mutableListOf<String>()

        override suspend fun <T> read(callback: suspend (SQLiteConnectionLease) -> T): T = write(callback)

        override suspend fun <T> write(callback: suspend (SQLiteConnectionLease) -> T): T =
            pool.write { callback(FinishingLease(WorkerLease(it))) }

        private inner class WorkerLease(private val lease: SQLiteConnectionLease) : SQLiteConnectionLease by lease {
            private var inTransaction = false

            override suspend fun isInTransaction() = inTransaction

            override fun isInTransactionSync() = inTransaction

            override suspend fun execSQL(sql: String) = run(sql) {
                lease.execSQL(sql)
                if (sql == "BEGIN") withContext(NonCancellable) { whileBeginning() }
            }

            override suspend fun <R> usePreparedAsync(sql: String, block: suspend (SQLiteStatement) -> R): R =
                run(sql) { lease.usePreparedAsync(sql, block) }

            private suspend fun <R> run(sql: String, statement: suspend () -> R): R {
                ran += sql
                val result = coroutineScope { statement() }
                // A cancelled coroutine doesn't get here.
                inTransaction = lease.isInTransaction()
                return result
            }
        }
    }
}
