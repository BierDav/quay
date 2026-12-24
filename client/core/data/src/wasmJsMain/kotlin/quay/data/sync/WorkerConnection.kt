package quay.data.sync

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.powersync.db.driver.SQLiteConnectionLease
import com.powersync.db.driver.SQLiteConnectionPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/** The tables and triggers Room notes changed tables in, for this connection. */
internal const val ROOM_TRACKING = "room_table_modification_"
private val PAGE = Regex("""LIMIT \d+ OFFSET \d+$""")
private val ROLLBACK = Regex("ROLLBACK( TRANSACTION)?", RegexOption.IGNORE_CASE)

/**
 * Room's connection to PowerSync's SQLite worker, which nobody publishes a Room driver for.
 *
 * The worker lends its connection to one user at a time, among all tabs. A statement of its own borrows it for that
 * statement, a transaction from BEGIN until it ends, and [open] until Room has its tables, so of two tabs opening
 * at once, the second finds them done.
 *
 * Some browsers have all tabs share one connection, where Room's temporary tables would be shared too. So each tab
 * gives them its own name.
 */
internal class WorkerConnection private constructor(
    private val pool: SQLiteConnectionPool,
    private val scope: CoroutineScope,
) : SQLiteConnection {
    private val tab = Random.nextInt(Int.MAX_VALUE)
    private val columnNames = mutableMapOf<String, List<String>>()
    private var opening = true
    private var held: HeldLease? = null
    private var transaction = false

    private class HeldLease(val connection: SQLiteConnectionLease, val done: CompletableDeferred<Unit>)

    override fun inTransaction(): Boolean = transaction

    override suspend fun prepare(sql: String): SQLiteStatement {
        val own = sql.replace(ROOM_TRACKING, "$ROOM_TRACKING${tab}_")
        val statement = WorkerStatement(own, readColumnNames(own))
        // Room asks these for their columns before their first row, and they are the same every time.
        if (own.startsWith("PRAGMA", ignoreCase = true)) statement.run()
        return statement
    }

    /** Lets others at the worker, once Room has opened the database. */
    fun opened() {
        opening = false
        release()
    }

    /** The worker closes with the pool; here only what this connection still holds is given back. */
    override fun close() = release()

    /** Room looks columns up by name before it runs a query, and the worker names them only with a result. */
    private suspend fun readColumnNames(sql: String): List<String> {
        if (!sql.trimStart().startsWith("SELECT", ignoreCase = true)) return emptyList()
        return columnNames.getOrPut(sql.replace(PAGE, "")) {
            // The worker sends names only with a row. A left join against an empty result gives us one
            // row of NULLs even for an empty library, without running the underlying query twice.
            val metadata = "SELECT q.* FROM (SELECT 1) LEFT JOIN (SELECT * FROM ($sql) LIMIT 0) AS q ON 0"
            withLease(metadata) { lease ->
                lease.usePreparedAsync(metadata) { statement ->
                    // Room generates anonymous parameters. The worker checks their count even for this probe.
                    repeat(sql.count { it == '?' }) { statement.bindNull(it + 1) }
                    check(statement.step())
                    List(statement.getColumnCount(), statement::getColumnName)
                }
            }
        }
    }

    /** Runs [sql] in [block], on the connection held for a transaction or else on one borrowed for it alone. */
    private suspend fun <T> withLease(sql: String, block: suspend (SQLiteConnectionLease) -> T): T {
        if (!scope.isActive) {
            // The database closes, and [hold] rolls back. A statement after that would run alone, and be kept.
            transaction = false
            release()
            throw CancellationException("The profile's database is closed")
        }
        if (held == null && !sql.isBegin()) return pool.write(block)
        val lease = (held ?: hold().also { held = it }).connection
        try {
            return block(lease)
        } finally {
            // After an error SQLite may have rolled back by itself. A ROLLBACK then fails, but ends it all the same.
            transaction = lease.isInTransaction() && !sql.matches(ROLLBACK)
            if (!transaction && !opening) release()
        }
    }

    private suspend fun hold(): HeldLease {
        val lent = CompletableDeferred<SQLiteConnectionLease>()
        val done = CompletableDeferred<Unit>()
        scope.launch {
            pool.write { lease ->
                var stopped = true
                try {
                    lent.complete(lease)
                    done.await()
                    stopped = false
                } finally {
                    // Stopped while a transaction began, the lease doesn't know of it yet.
                    if (stopped || lease.isInTransaction()) {
                        withContext(NonCancellable) { runCatching { lease.execSQL("ROLLBACK") } }
                    }
                }
            }
        }.invokeOnCompletion { cause ->
            // A lease the worker doesn't give fails who asked, instead of leaving them waiting.
            if (cause != null) lent.completeExceptionally(cause)
        }
        return try {
            HeldLease(lent.await(), done)
        } catch (cancelled: CancellationException) {
            done.complete(Unit)
            throw cancelled
        }
    }

    private fun release() {
        held?.done?.complete(Unit)
        held = null
    }

    /** A statement the worker runs in one go, all its rows at once, at the first [step]. */
    private inner class WorkerStatement(private val sql: String, private val columns: List<String>) : SQLiteStatement {
        private val bindings = mutableMapOf<Int, (SQLiteStatement) -> Unit>()

        /** The worker's rows, which stay readable after its lease ended. */
        private var result: SQLiteStatement? = null
        private var firstRow: Boolean? = null

        suspend fun run() {
            val exact = if (columns.isEmpty()) sql else withExactLongs(sql, columns.size)
            withLease(sql) { lease ->
                lease.usePreparedAsync(exact) { statement ->
                    bindings.values.forEach { it(statement) }
                    firstRow = statement.step()
                    result = statement
                }
            }
        }

        override suspend fun step(): Boolean {
            if (result == null) run()
            return firstRow?.also { firstRow = null } ?: rows().step()
        }

        private fun rows() = checkNotNull(result) { "step() must come first: $sql" }

        override fun bindBlob(index: Int, value: ByteArray) = bindings.set(index) { it.bindBlob(index, value) }

        override fun bindDouble(index: Int, value: Double) = bindings.set(index) { it.bindDouble(index, value) }

        override fun bindLong(index: Int, value: Long) = bindings.set(index) { it.bindLong(index, value) }

        override fun bindText(index: Int, value: String) = bindings.set(index) { it.bindText(index, value) }

        override fun bindNull(index: Int) = bindings.set(index) { it.bindNull(index) }

        override fun getBlob(index: Int): ByteArray = rows().getBlob(index)

        override fun getDouble(index: Int): Double = rows().getDouble(index)

        override fun getLong(index: Int): Long = rows().getExactLong(index)

        override fun getText(index: Int): String = rows().getText(index)

        override fun isNull(index: Int): Boolean = rows().isNull(index)

        override fun getColumnCount(): Int = if (columns.isNotEmpty()) columns.size else result?.getColumnCount() ?: 0

        override fun getColumnName(index: Int): String = columns.getOrNull(index) ?: rows().getColumnName(index)

        override fun getColumnType(index: Int): Int = rows().getColumnType(index)

        override fun reset() {
            result = null
            firstRow = null
        }

        override fun clearBindings() = bindings.clear()

        override fun close() = reset()
    }

    companion object {
        suspend fun open(pool: SQLiteConnectionPool, scope: CoroutineScope): WorkerConnection =
            WorkerConnection(pool, scope).also { it.held = it.hold() }
    }
}
