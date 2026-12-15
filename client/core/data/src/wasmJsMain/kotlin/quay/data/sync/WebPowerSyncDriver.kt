package quay.data.sync

import androidx.sqlite.SQLiteStatement
import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.PowerSyncDatabase
import com.powersync.db.driver.SQLiteConnectionLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The browser's SQLDelight driver over a [PowerSyncDatabase].
 *
 * A port of PowerSync's `integration-sqldelight` `PowerSyncDriver`, which is not published for the
 * web: statements in the SQLite web worker step asynchronously, so every cursor read here is a
 * [QueryResult.AsyncValue] (the schema is generated with `generateAsync`).
 */
@OptIn(ExperimentalPowerSyncAPI::class)
internal class WebPowerSyncDriver(private val db: PowerSyncDatabase, private val scope: CoroutineScope) : SqlDriver {
    private var transaction: WebPowerSyncTransaction? = null
    private val listeners = mutableMapOf<Query.Listener, Job>()

    private suspend fun <T> withConnection(body: suspend (SQLiteConnectionLease) -> T): T {
        transaction?.let { tx -> return body(tx.connection) }
        return db.useConnection(readOnly = false) { body(it) }
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = QueryResult.AsyncValue {
        // RETURNING statements also come through here, so always use the write connection.
        withConnection { connection ->
            connection.usePreparedAsync(sql) { stmt ->
                val wrapper = WebStatement(stmt)
                binders?.invoke(wrapper)
                mapper(wrapper).await()
            }
        }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = QueryResult.AsyncValue {
        withConnection { connection ->
            connection.usePreparedAsync(sql) { stmt ->
                binders?.invoke(WebStatement(stmt))
                var hasRow = stmt.step()
                while (hasRow) hasRow = stmt.step()
            }
            connection.usePreparedAsync("SELECT changes()") {
                check(it.step())
                it.getLong(0)
            }
        }
    }

    override fun newTransaction(): QueryResult<Transacter.Transaction> = QueryResult.AsyncValue {
        val tx = transaction?.let { WebPowerSyncTransaction(it) } ?: newOutermostTransaction()
        tx.begin()
        transaction = tx
        tx
    }

    private suspend fun newOutermostTransaction(): WebPowerSyncTransaction {
        val connectionAvailable = CompletableDeferred<SQLiteConnectionLease>()
        val connectionDone = CompletableDeferred<Unit>()
        scope.launch {
            db.useConnection(readOnly = false) { lease ->
                connectionAvailable.complete(lease)
                connectionDone.await()
                // A BEGIN that ran after its caller gave up, or a failed COMMIT, must not outlive the lease.
                if (lease.isInTransaction()) lease.execSQL("ROLLBACK")
            }
        }.invokeOnCompletion { cause ->
            // A lease that could not be acquired fails the caller instead of leaving it waiting.
            if (cause != null) connectionAvailable.completeExceptionally(cause)
        }
        val lease = try {
            connectionAvailable.await()
        } catch (cancelled: CancellationException) {
            connectionDone.complete(Unit)
            throw cancelled
        }
        return WebPowerSyncTransaction(this, lease, connectionDone)
    }

    override fun currentTransaction(): Transacter.Transaction? = transaction

    fun endTransaction(ended: WebPowerSyncTransaction) {
        check(transaction === ended) { "Ending transaction that isn't the latest one" }
        transaction = ended.outer
    }

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        val job = scope.launch {
            db.onChange(queryKeys.toSet(), triggerImmediately = false).collect {
                listener.queryResultsChanged()
            }
        }
        listeners.put(listener, job)?.cancel(CancellationException("Listener has been replaced"))
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        listeners.remove(listener)?.cancel(CancellationException("Listener has been removed"))
    }

    override fun notifyListeners(vararg queryKeys: String) {
        // PowerSync's update hooks already notify listeners.
    }

    override fun close() {
        listeners.values.forEach { it.cancel(CancellationException("Driver closed")) }
        listeners.clear()
    }
}

internal class WebPowerSyncTransaction(
    private val driver: WebPowerSyncDriver,
    val connection: SQLiteConnectionLease,
    private val returnLease: CompletableDeferred<Unit>,
    private val depth: Int = 0,
    val outer: WebPowerSyncTransaction? = null,
) : Transacter.Transaction() {
    override val enclosingTransaction: WebPowerSyncTransaction? get() = outer

    constructor(outer: WebPowerSyncTransaction) :
        this(outer.driver, outer.connection, outer.returnLease, outer.depth + 1, outer)

    private fun end() {
        driver.endTransaction(this)
        if (depth == 0) returnLease.complete(Unit)
    }

    /** Opens the transaction; it is not registered with the driver yet, so a failure only returns the lease. */
    suspend fun begin() {
        if (depth == 0) {
            var begun = false
            try {
                // Not cancellable: PowerSync must see the worker's answer, or its transaction flag (checked before the
                // lease is returned) could miss a BEGIN that ran.
                withContext(NonCancellable) { connection.execSQL("BEGIN EXCLUSIVE") }
                // A caller cancelled meanwhile gets no transaction; the lease holder rolls the BEGIN back.
                currentCoroutineContext().ensureActive()
                begun = true
            } finally {
                if (!begun) returnLease.complete(Unit)
            }
        } else {
            connection.execSQL("SAVEPOINT s$depth")
        }
    }

    override fun endTransaction(successful: Boolean): QueryResult<Unit> = QueryResult.AsyncValue {
        try {
            if (depth == 0) {
                connection.execSQL(if (successful) "COMMIT" else "ROLLBACK")
            } else {
                connection.execSQL(if (successful) "RELEASE s$depth" else "ROLLBACK TRANSACTION TO SAVEPOINT s$depth")
            }
        } finally {
            // Hand the driver back to the enclosing transaction (and the lease back to PowerSync) even on failure.
            end()
        }
    }
}

private class WebStatement(private val stmt: SQLiteStatement) :
    SqlPreparedStatement,
    SqlCursor {
    override fun bindBytes(index: Int, bytes: ByteArray?) =
        if (bytes == null) stmt.bindNull(index + 1) else stmt.bindBlob(index + 1, bytes)

    override fun bindLong(index: Int, long: Long?) =
        if (long == null) stmt.bindNull(index + 1) else stmt.bindLong(index + 1, long)

    override fun bindDouble(index: Int, double: Double?) =
        if (double == null) stmt.bindNull(index + 1) else stmt.bindDouble(index + 1, double)

    override fun bindString(index: Int, string: String?) =
        if (string == null) stmt.bindNull(index + 1) else stmt.bindText(index + 1, string)

    override fun bindBoolean(index: Int, boolean: Boolean?) =
        if (boolean == null) stmt.bindNull(index + 1) else stmt.bindLong(index + 1, if (boolean) 1L else 0L)

    override fun next(): QueryResult<Boolean> = QueryResult.AsyncValue { stmt.step() }

    override fun getString(index: Int): String? = if (stmt.isNull(index)) null else stmt.getText(index)

    override fun getLong(index: Int): Long? = if (stmt.isNull(index)) null else stmt.getLong(index)

    override fun getBytes(index: Int): ByteArray? = if (stmt.isNull(index)) null else stmt.getBlob(index)

    override fun getDouble(index: Int): Double? = if (stmt.isNull(index)) null else stmt.getDouble(index)

    override fun getBoolean(index: Int): Boolean? = if (stmt.isNull(index)) null else stmt.getLong(index) != 0L
}
