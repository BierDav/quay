package quay.data.sync

import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import kotlinx.coroutines.CoroutineScope
import quay.data.db.QuayDatabase

/**
 * Opens the SQLite connections behind a profile's database: PowerSync's `PersistentConnectionFactory` on Android and
 * macOS, a SQLite web worker in the browser.
 */
expect interface QuayConnectionFactory

/** One database file as PowerSync writes it and as Room reads it. Closing [powerSync] closes both. */
internal class OpenDatabase(val powerSync: PowerSyncDatabase, val room: QuayDatabase)

/** Opens (or creates) the database [dbFilename], with PowerSync's [schema] and Room's tables next to each other. */
internal expect fun openDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): OpenDatabase
