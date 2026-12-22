package quay.sqlite

import app.cash.sqldelight.Query
import app.cash.sqldelight.SuspendingTransacter
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlin.concurrent.Volatile

/**
 * SQLDelight's driver over a [SqliteDatabase], for schemas generated with `generateAsync`: every statement waits for
 * the connection without blocking a thread, and a transaction keeps it from its first statement to its last.
 */
class SqliteDriver(private val database: SqliteDatabase) :
    SqlDriver,
    SuspendingTransacter.TransactionDispatcher {
    private val listenersLock = Lock()
    private val listeners = mutableMapOf<Query.Listener, Set<String>>()

    @Volatile
    private var transaction: OpenTransaction? = null

    private val changes = database.onTablesChanged { changed ->
        val affected = locked(listenersLock) {
            listeners.filterValues { keys -> keys.any { it in changed } }.keys.toList()
        }
        affected.forEach { it.queryResultsChanged() }
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = QueryResult.AsyncValue {
        database.use { session ->
            session.prepare(sql) { statement ->
                val row = StatementAdapter(statement)
                binders?.invoke(row)
                mapper(row).await()
            }
        }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = QueryResult.AsyncValue {
        database.use { session -> session.execute(sql) { binders?.invoke(StatementAdapter(it)) } }
    }

    /** SQLDelight runs each transaction in here, so the whole of it holds the connection. */
    override suspend fun <R> dispatch(transaction: suspend () -> R): R = database.use { transaction() }

    override fun newTransaction(): QueryResult<Transacter.Transaction> = QueryResult.AsyncValue {
        database.use { session ->
            // Taken from the driver only here, where the connection is held: another coroutine's transaction is over.
            val enclosing = if (session.inTransaction) transaction else null
            val depth = if (enclosing == null) 0 else enclosing.depth + 1
            session.execute(if (depth == 0) "BEGIN IMMEDIATE" else "SAVEPOINT s$depth")
            OpenTransaction(session, depth, enclosing).also { transaction = it }
        }
    }

    override fun currentTransaction(): Transacter.Transaction? = transaction

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        val keys = queryKeys.toSet()
        locked(listenersLock) { listeners[listener] = listeners[listener].orEmpty() + keys }
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        locked(listenersLock) {
            val left = listeners[listener].orEmpty() - queryKeys.toSet()
            if (left.isEmpty()) listeners.remove(listener) else listeners[listener] = left
        }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        // SQLite itself reports what was written (SqliteDatabase.onTablesChanged), including by others than SQLDelight.
    }

    /** Stops listening. The [SqliteDatabase] belongs to whoever opened it. */
    override fun close() {
        changes.close()
        locked(listenersLock) { listeners.clear() }
    }

    private inner class OpenTransaction(
        private val session: SqliteSession,
        val depth: Int,
        private val enclosing: OpenTransaction?,
    ) : Transacter.Transaction() {
        override val enclosingTransaction: Transacter.Transaction? get() = enclosing

        // Without a suspension point, so that a cancelled transaction still rolls back.
        override fun endTransaction(successful: Boolean): QueryResult<Unit> = QueryResult.AsyncValue {
            transaction = enclosing
            when {
                depth > 0 && successful -> session.execute("RELEASE s$depth")

                depth > 0 -> {
                    session.execute("ROLLBACK TO s$depth")
                    session.execute("RELEASE s$depth")
                }

                // SQLite may have rolled back by itself already, for example when the disk is full.
                !successful && !session.inTransaction -> Unit

                else -> session.execute(if (successful) "COMMIT" else "ROLLBACK")
            }
        }
    }
}

private class StatementAdapter(private val statement: SqliteStatement) :
    SqlPreparedStatement,
    SqlCursor {
    override fun bindBytes(index: Int, bytes: ByteArray?) =
        if (bytes == null) statement.bindNull(index) else statement.bindBlob(index, bytes)

    override fun bindLong(index: Int, long: Long?) =
        if (long == null) statement.bindNull(index) else statement.bindLong(index, long)

    override fun bindDouble(index: Int, double: Double?) =
        if (double == null) statement.bindNull(index) else statement.bindDouble(index, double)

    override fun bindString(index: Int, string: String?) =
        if (string == null) statement.bindNull(index) else statement.bindText(index, string)

    override fun bindBoolean(index: Int, boolean: Boolean?) =
        if (boolean == null) statement.bindNull(index) else statement.bindLong(index, if (boolean) 1L else 0L)

    override fun next(): QueryResult<Boolean> = QueryResult.Value(statement.step())

    override fun getString(index: Int): String? = if (statement.isNull(index)) null else statement.getText(index)

    override fun getLong(index: Int): Long? = if (statement.isNull(index)) null else statement.getLong(index)

    override fun getBytes(index: Int): ByteArray? = if (statement.isNull(index)) null else statement.getBlob(index)

    override fun getDouble(index: Int): Double? = if (statement.isNull(index)) null else statement.getDouble(index)

    override fun getBoolean(index: Int): Boolean? = if (statement.isNull(index)) null else statement.getLong(index) != 0L
}
