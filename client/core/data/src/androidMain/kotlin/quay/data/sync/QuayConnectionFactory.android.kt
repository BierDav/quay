package quay.data.sync

import app.cash.sqldelight.db.SqlDriver
import com.powersync.PersistentConnectionFactory
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import com.powersync.integrations.sqldelight.PowerSyncDriver
import kotlinx.coroutines.CoroutineScope

actual typealias QuayConnectionFactory = PersistentConnectionFactory

internal actual fun openPowerSyncDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): PowerSyncDatabase = PowerSyncDatabase(
    factory = factory,
    schema = schema,
    dbFilename = dbFilename,
    scope = scope,
    dbDirectory = dbDirectory,
)

internal actual fun powerSyncSqlDriver(db: PowerSyncDatabase, scope: CoroutineScope): SqlDriver =
    PowerSyncDriver(db = db, scope = scope)
