package quay.data.sync

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.useReaderConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.execSQL
import com.powersync.PersistentConnectionFactory
import com.powersync.PowerSyncDatabase
import com.powersync.PowerSyncException
import com.powersync.db.driver.SQLiteConnectionLease
import com.powersync.db.driver.SQLiteConnectionPool
import com.powersync.db.schema.Schema
import com.powersync.integrations.room.RoomConnectionPool
import com.powersync.utils.generateLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.data.db.QuayDatabase
import quay.data.db.QuayDatabaseConstructor
import quay.data.db.recreatingTables
import kotlin.concurrent.Volatile

actual typealias QuayConnectionFactory = PersistentConnectionFactory

/** As many as PowerSync's own pool has. */
private const val READERS = 5

/** Room owns the connections here, and PowerSync works on them through its Room integration. */
internal actual fun openDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): OpenDatabase {
    val path = dbDirectory?.let { "$it/$dbFilename" } ?: factory.resolveDefaultDatabasePath(dbFilename)
    val driver = PowerSyncExtensionDriver(factory, dbFilename, dbDirectory)
    val room = Room.databaseBuilder<QuayDatabase>(path, factory = QuayDatabaseConstructor::initialize)
        .setDriver(driver)
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .setMultipleConnectionPool(maxNumOfReaders = READERS, maxNumOfWriters = 1)
        .recreatingTables()
        .build()
    val powerSync = PowerSyncDatabase.opened(
        pool = ClosingRoomPool(room, driver),
        scope = scope,
        schema = schema,
        identifier = path,
        // Kermit's own Logger would log every synced row, in release builds too.
        logger = generateLogger(null),
    )
    return OpenDatabase(powerSync, room)
}

/** Opens connections with PowerSync's extension loaded, set up as PowerSync sets up its own. */
private class PowerSyncExtensionDriver(
    private val factory: PersistentConnectionFactory,
    private val dbFilename: String,
    private val dbDirectory: String?,
) : SQLiteDriver {
    private val opened = MutableStateFlow(emptyList<ClosableConnection>())

    /**
     * Set once the database closes. A connection only takes up one of Room's places for a reader then, so an empty
     * database in memory does: SQLite may refuse another one to the file, and that must not look like a free place.
     */
    @Volatile var closing = false

    override fun open(fileName: String): SQLiteConnection {
        val connection = ClosableConnection(
            if (closing) factory.openInMemoryConnection() else factory.openConnection(dbFilename, dbDirectory),
        )
        opened.update { it + connection }
        return connection.apply {
            execSQL("PRAGMA busy_timeout = 30000")
            execSQL("PRAGMA cache_size = -${50 * 1024}")
            execSQL("PRAGMA journal_size_limit = ${6 * 1024 * 1024}")
            execSQL("PRAGMA recursive_triggers = TRUE")
        }
    }

    /**
     * Closes what Room left open: it forgets a connection whose query was cancelled while it opened, and that one
     * would hold on to the file of a profile that signed out.
     */
    fun closeAll() = opened.value.forEach { it.close() }
}

/**
 * A connection that may close before Room takes it back from its last query. Room then asks it for an open
 * transaction, and an error there would leave the queries waiting for a connection waiting for good.
 */
private class ClosableConnection(private val connection: SQLiteConnection) : SQLiteConnection by connection {
    @Volatile private var closed = false

    override fun inTransaction(): Boolean = !closed && connection.inTransaction()

    override fun close() {
        if (closed) return
        closed = true
        connection.close()
    }
}

/**
 * Takes the write lock where PowerSync begins a transaction, and so waits for another process on the same database.
 * PowerSync reads first and locks with its first write, which SQLite refuses at once if the other one wrote in between.
 */
private class WriteLease(private val lease: SQLiteConnectionLease) : SQLiteConnectionLease by lease {
    override suspend fun execSQL(sql: String) = lease.execSQL(if (sql == "BEGIN") "BEGIN IMMEDIATE" else sql)
}

/**
 * PowerSync's way to Room's connections. Closing it ends every write for good and closes Room once no query runs:
 * Room alone would close a connection in the middle of a query, which crashes inside SQLite.
 */
private class ClosingRoomPool(
    private val room: QuayDatabase,
    private val driver: PowerSyncExtensionDriver,
    private val pool: SQLiteConnectionPool = RoomConnectionPool(room),
) : SQLiteConnectionPool by pool {
    private val writing = Mutex()
    private var closed = false

    override suspend fun <T> write(callback: suspend (SQLiteConnectionLease) -> T): T = writing.withLock {
        if (closed) throw PowerSyncException("The database is closed", cause = null)
        pool.write { callback(WriteLease(it)) }
    }

    override suspend fun <R> withAllConnections(
        action: suspend (writer: SQLiteConnectionLease, readers: List<SQLiteConnectionLease>) -> R,
    ) {
        write { action(it, emptyList()) }
    }

    override suspend fun close() {
        writing.withLock { closed = true }
        pool.close()
        driver.closing = true
        coroutineScope {
            val roomClosed = CompletableDeferred<Unit>()
            // Room lends out this many readers at most. With all of them held here, no query has one.
            val idleReaders = List(READERS) { CompletableDeferred<Unit>() }
            idleReaders.forEach { idle ->
                launch {
                    runCatching {
                        room.useReaderConnection {
                            idle.complete(Unit)
                            roomClosed.await()
                        }
                    }
                    // Fails only if Room is closed already.
                    idle.complete(Unit)
                }
            }
            idleReaders.awaitAll()
            // Room's own writes, which only keep track of changed tables, hold this up until they are done.
            room.close()
            driver.closeAll()
            roomClosed.complete(Unit)
        }
    }
}
