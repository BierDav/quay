@file:Suppress("MatchingDeclarationName") // The actual interface plus its TV factory function.

package quay.data.sync

import System.IO.Path
import app.cash.sqldelight.db.SqlDriver
import com.powersync.LocalPowerSyncDatabase
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import kotlinx.coroutines.CoroutineScope
import quay.sqlite.SqliteDriver

/** Where the TV keeps its profile databases. They hold what the TV writes itself; nothing syncs them yet. */
actual interface QuayConnectionFactory {
    /** The directory under the app's data folder (Tizen `Application.Current.DirectoryInfo.Data`). */
    val dataDirectory: String
}

/** The TV's [QuayConnectionFactory]. */
fun QuayConnectionFactory(dataDirectory: String): QuayConnectionFactory = object : QuayConnectionFactory {
    override val dataDirectory: String = dataDirectory
}

@Suppress("UnusedParameter") // The database starts no coroutines of its own.
internal actual fun openPowerSyncDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): PowerSyncDatabase = LocalPowerSyncDatabase(Path.Combine(dbDirectory ?: factory.dataDirectory, dbFilename), schema)

@Suppress("UnusedParameter")
internal actual fun powerSyncSqlDriver(db: PowerSyncDatabase, scope: CoroutineScope): SqlDriver =
    SqliteDriver((db as LocalPowerSyncDatabase).sqlite)
