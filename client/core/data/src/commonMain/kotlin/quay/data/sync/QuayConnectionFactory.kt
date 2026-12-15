package quay.data.sync

import app.cash.sqldelight.db.SqlDriver
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import kotlinx.coroutines.CoroutineScope

/**
 * Opens the SQLite connections behind a profile's PowerSync database: PowerSync's
 * `PersistentConnectionFactory` on Android and macOS, a SQLite web worker in the browser.
 */
expect interface QuayConnectionFactory

/** Opens (or creates) the PowerSync database [dbFilename] with [schema]. */
internal expect fun openPowerSyncDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): PowerSyncDatabase

/** A SQLDelight driver that runs its queries on [db], so SQLDelight writes reach PowerSync's upload queue. */
internal expect fun powerSyncSqlDriver(db: PowerSyncDatabase, scope: CoroutineScope): SqlDriver
