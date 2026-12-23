@file:Suppress("MatchingDeclarationName") // The actual interface plus its browser factory function.

package quay.data.sync

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import com.powersync.PowerSyncDatabase
import com.powersync.db.driver.SQLiteConnectionLease
import com.powersync.db.driver.SQLiteConnectionPool
import com.powersync.db.schema.Schema
import com.powersync.utils.generateLogger
import com.powersync.web.WebConnectionFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.db.QuayDatabase
import quay.data.db.QuayDatabaseConstructor
import quay.data.db.recreatingTables

/** Opens databases in PowerSync's SQLite web worker (OPFS or IndexedDB, whichever the browser offers). */
actual interface QuayConnectionFactory {
    fun connections(scope: CoroutineScope): WebConnectionFactory
}

/** The browser's [QuayConnectionFactory]. */
fun QuayConnectionFactory(): QuayConnectionFactory = object : QuayConnectionFactory {
    override fun connections(scope: CoroutineScope): WebConnectionFactory = WebConnectionFactory(scope)
}

/** The worker owns the connection here: PowerSync uses it as without Room, and Room through [WorkerConnection]. */
internal actual fun openDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): OpenDatabase {
    val identifier = dbDirectory.orEmpty() + dbFilename
    val worker = FinishingPool(factory.connections(scope).openPool { open(identifier) })
    val roomJob = Job(scope.coroutineContext.job)
    val room = Room.databaseBuilder<QuayDatabase>(identifier, factory = QuayDatabaseConstructor::initialize)
        .setDriver(
            object : SQLiteDriver {
                override suspend fun open(fileName: String): SQLiteConnection =
                    WorkerConnection.open(worker, CoroutineScope(scope.coroutineContext + roomJob))
            },
        )
        .setSingleConnectionPool()
        .setQueryCoroutineContext(Dispatchers.Default + roomJob)
        .recreatingTables()
        .addCallback(
            object : RoomDatabase.Callback() {
                override suspend fun onOpen(connection: SQLiteConnection) = (connection as WorkerConnection).opened()
            },
        )
        .build()
    val otherTabs = OtherTabs(identifier) { scope.launch(roomJob) { room.refreshAll() } }
    roomJob.invokeOnCompletion { otherTabs.close() }
    // Room hears of what PowerSync changed, in this tab, from the worker.
    scope.launch(roomJob) {
        worker.updates.collect { changed ->
            if (changed.any { it.startsWith("quay_") }) {
                room.invalidationTracker.refreshAsync()
                otherTabs.changed()
            }
        }
    }
    val powerSync = PowerSyncDatabase.opened(
        pool = object : SQLiteConnectionPool by worker {
            // Room's own close would wait for its queries in a busy loop, on the tab's only thread.
            override suspend fun close() = withContext(NonCancellable) {
                // Once the worker is closed it takes no more statements, so Room has to end its transaction before.
                roomJob.cancelAndJoin()
                worker.close()
            }
        },
        scope = scope,
        schema = schema,
        identifier = identifier,
        // Kermit's own Logger would log every synced row, in release builds too.
        logger = generateLogger(null),
    )
    return OpenDatabase(powerSync, room)
}

/** The worker's connection, lent to PowerSync and Room only as a [FinishingLease]. */
private class FinishingPool(private val pool: SQLiteConnectionPool) : SQLiteConnectionPool by pool {
    override suspend fun <T> read(callback: suspend (SQLiteConnectionLease) -> T): T =
        pool.read { callback(FinishingLease(it)) }

    override suspend fun <T> write(callback: suspend (SQLiteConnectionLease) -> T): T =
        pool.write { callback(FinishingLease(it)) }

    override suspend fun <R> withAllConnections(
        action: suspend (writer: SQLiteConnectionLease, readers: List<SQLiteConnectionLease>) -> R,
    ) = pool.withAllConnections { writer, readers -> action(FinishingLease(writer), readers.map(::FinishingLease)) }
}
