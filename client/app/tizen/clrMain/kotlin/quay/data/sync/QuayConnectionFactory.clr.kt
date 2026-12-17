@file:Suppress("MatchingDeclarationName") // The actual interface plus its TV factory function.

package quay.data.sync

import app.cash.sqldelight.db.SqlDriver
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import kotlinx.coroutines.CoroutineScope

/**
 * Where the TV keeps its profile databases. Stub: the decision in docs/tizen-dotnet.md is SQLDelight on
 * Microsoft.Data.Sqlite with PowerSync's .NET SDK behind a `com.powersync` façade; until those exist the TV opens
 * no local database.
 */
actual interface QuayConnectionFactory {
    /** The directory under the app's data folder (Tizen `Application.Current.DirectoryInfo.Data`). */
    val dataDirectory: String
}

/** The TV's [QuayConnectionFactory]. */
fun QuayConnectionFactory(dataDirectory: String): QuayConnectionFactory = object : QuayConnectionFactory {
    override val dataDirectory: String = dataDirectory
}

internal actual fun openPowerSyncDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): PowerSyncDatabase = TODO("PowerSync on the CLR: docs/tizen-dotnet.md#powersync-and-sqldelight")

internal actual fun powerSyncSqlDriver(db: PowerSyncDatabase, scope: CoroutineScope): SqlDriver =
    TODO("SQLDelight driver on Microsoft.Data.Sqlite: docs/tizen-dotnet.md#powersync-and-sqldelight")
