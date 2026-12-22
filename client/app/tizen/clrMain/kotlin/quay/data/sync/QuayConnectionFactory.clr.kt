package quay.data.sync

import app.cash.sqldelight.db.SqlDriver
import com.powersync.DatabaseDriverFactory
import com.powersync.PersistentConnectionFactory
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import com.powersync.integrations.sqldelight.PowerSyncDriver
import kotlinx.coroutines.CoroutineScope

actual typealias QuayConnectionFactory = PersistentConnectionFactory

/** The TV's [QuayConnectionFactory], which keeps the profiles' databases in [dataDirectory] (Tizen `Application.Current.DirectoryInfo.Data`). */
fun QuayConnectionFactory(dataDirectory: String): QuayConnectionFactory = DatabaseDriverFactory(dataDirectory)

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
