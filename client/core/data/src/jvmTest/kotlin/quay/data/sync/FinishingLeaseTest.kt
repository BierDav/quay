package quay.data.sync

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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** PowerSync on a connection that, as in its web driver, drops what a statement did once its coroutine is cancelled. */
class FinishingLeaseTest {
    @Test
    fun `a transaction cancelled while it begins does not stay open`() = runBlocking {
        val connection = DatabaseDriverFactory().openInMemoryConnection()
        val worker = WorkerPool(SingleConnectionPool(connection))
        val powerSync = PowerSyncDatabase.opened(
            pool = worker,
            scope = this,
            schema = Schema(Table("progress", listOf(Column.text("title")))),
            identifier = "finishing-lease",
            logger = generateLogger(null),
        )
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
        cancelled.cancelAndJoin()

        // Outside a transaction this is stored at once, and inside a forgotten one it never is.
        powerSync.execute("INSERT INTO progress (id, title) VALUES ('2', 'after')")
        assertFalse(connection.inTransaction())
        powerSync.writeTransactionAsync {
            it.executeAsync("UPDATE progress SET title = 'changed' WHERE id = '2'", null)
        }
        assertEquals(
            listOf("before", "changed"),
            powerSync.getAll("SELECT title FROM progress ORDER BY id") { it.getString(0)!! },
        )
        powerSync.close()
    }

    private class WorkerPool(private val pool: SQLiteConnectionPool) : SQLiteConnectionPool by pool {
        var whileBeginning: suspend () -> Unit = {}

        override suspend fun <T> read(callback: suspend (SQLiteConnectionLease) -> T): T = write(callback)

        override suspend fun <T> write(callback: suspend (SQLiteConnectionLease) -> T): T =
            pool.write { callback(FinishingLease(WorkerLease(it))) }

        private inner class WorkerLease(private val lease: SQLiteConnectionLease) : SQLiteConnectionLease by lease {
            private var inTransaction = false

            override suspend fun isInTransaction() = inTransaction

            override fun isInTransactionSync() = inTransaction

            override suspend fun execSQL(sql: String) {
                coroutineScope {
                    lease.execSQL(sql)
                    if (sql == "BEGIN") withContext(NonCancellable) { whileBeginning() }
                }
                // A cancelled coroutine doesn't get here.
                inTransaction = lease.isInTransaction()
            }
        }
    }
}
