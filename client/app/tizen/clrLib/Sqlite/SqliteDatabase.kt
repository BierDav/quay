package quay.sqlite

import Microsoft.Data.Sqlite.SqliteConnection
import Microsoft.Data.Sqlite.SqliteConnectionStringBuilder
import SQLitePCL.Batteries_V2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One SQLite database and the single connection everything in the app shares: SQLDelight's driver and the PowerSync
 * façade both run on it, so each sees the other's writes at once. The file at [path] (`:memory:` for none) is opened,
 * and created when it doesn't exist, by the first [use], never on the thread that constructs this.
 *
 * @param onOpen prepares the connection before anyone else gets it, such as by installing the schema.
 */
class SqliteDatabase(private val path: String, private val onOpen: (SqliteSession) -> Unit = {}) {
    private val mutex = Mutex()
    private val listenersLock = Lock()
    private var listeners: List<(Set<String>) -> Unit> = emptyList()

    // Only touched by whoever holds [mutex]. SQLite calls back into [written] while a statement runs.
    private var opened: Connection? = null
    private var closed = false
    private val written = mutableSetOf<String>()

    /**
     * Runs [block] with the connection to itself, off the caller's thread. Everyone else waits meanwhile; a call from
     * inside [block] joins it instead, so whatever runs in a transaction belongs to that transaction.
     */
    suspend fun <T> use(block: suspend (SqliteSession) -> T): T {
        val held = currentCoroutineContext()[Lease]
        if (held != null && held.database === this && held.active) return block(held.session)
        return withContext(Dispatchers.Default) {
            mutex.withLock {
                // As ActiveProfileHost does: a page may still ask in the moment its profile closes, which ends its work and
                // must not end the app.
                if (closed) throw CancellationException("The database is closed")
                val lease = Lease(this@SqliteDatabase, (opened ?: open().also { opened = it }).session)
                try {
                    withContext(lease) { block(lease.session) }
                } finally {
                    lease.active = false
                    // A block that failed or was cancelled in a transaction must not leave it to the next caller.
                    if (lease.session.inTransaction) lease.session.execute("ROLLBACK")
                    // Even when the block failed: what it had committed before is in the database.
                    val changed = written.toSet()
                    written.clear()
                    report(changed)
                }
            }
        }
    }

    /**
     * Calls [listener] with the names of the tables each finished [use] wrote to, until the result is closed. It runs
     * while the connection is still held, so it must only pass the news on.
     */
    fun onTablesChanged(listener: (Set<String>) -> Unit): AutoCloseable {
        locked(listenersLock) { listeners = listeners + listener }
        return AutoCloseable { locked(listenersLock) { listeners = listeners.filter { it !== listener } } }
    }

    /** Waits for the current [use] and closes the connection. Safe to call more than once. */
    suspend fun close() = mutex.withLock {
        if (closed) return@withLock
        closed = true
        opened?.connection?.Dispose()
        opened = null
    }

    private fun open(): Connection {
        Batteries_V2.Init()
        val options = SqliteConnectionStringBuilder()
        options.DataSource = path
        // A pooled connection would keep the file open after close().
        options.Pooling = false
        val connection = SqliteConnection(options.ConnectionString)
        try {
            connection.Open()
            val session = SqliteSession(checkNotNull(connection.Handle) { "The connection is not open" })
            session.execute("PRAGMA journal_mode = WAL")
            session.execute("PRAGMA synchronous = NORMAL")
            onOpen(session)
            session.onWrite(written = { written.add(it) }, rolledBack = { written.clear() })
            return Connection(connection, session)
        } catch (e: Throwable) {
            connection.Dispose()
            throw e
        }
    }

    private fun report(changed: Set<String>) {
        if (changed.isEmpty()) return
        val current = locked(listenersLock) { listeners }
        current.forEach { it(changed) }
    }

    /** Marks a coroutine that is running inside [use]. */
    private class Lease(val database: SqliteDatabase, val session: SqliteSession) : AbstractCoroutineContextElement(Lease) {
        /** False once [use] returned: a coroutine started in the block may outlive it, and must then queue up again. */
        @Volatile
        var active = true

        companion object Key : CoroutineContext.Key<Lease>
    }

    private class Connection(val connection: SqliteConnection, val session: SqliteSession)
}
