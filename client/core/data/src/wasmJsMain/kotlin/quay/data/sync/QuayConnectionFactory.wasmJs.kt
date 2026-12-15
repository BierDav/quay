@file:Suppress("MatchingDeclarationName") // The actual interface plus its browser factory function.

package quay.data.sync

import app.cash.sqldelight.db.SqlDriver
import co.touchlab.kermit.Logger
import com.powersync.PowerSyncDatabase
import com.powersync.db.schema.Schema
import com.powersync.web.WebConnectionFactory
import kotlinx.coroutines.CoroutineScope

/** Opens databases in PowerSync's SQLite web worker (OPFS or IndexedDB, whichever the browser offers). */
actual interface QuayConnectionFactory {
    fun connections(scope: CoroutineScope): WebConnectionFactory
}

/** The browser's [QuayConnectionFactory]. */
fun QuayConnectionFactory(): QuayConnectionFactory = object : QuayConnectionFactory {
    override fun connections(scope: CoroutineScope): WebConnectionFactory = WebConnectionFactory(scope)
}

internal actual fun openPowerSyncDatabase(
    factory: QuayConnectionFactory,
    schema: Schema,
    dbFilename: String,
    dbDirectory: String?,
    scope: CoroutineScope,
): PowerSyncDatabase {
    val identifier = dbDirectory.orEmpty() + dbFilename
    return PowerSyncDatabase.opened(
        pool = factory.connections(scope).openPool { open(identifier) },
        scope = scope,
        schema = schema,
        identifier = identifier,
        logger = Logger,
    )
}

internal actual fun powerSyncSqlDriver(db: PowerSyncDatabase, scope: CoroutineScope): SqlDriver =
    WebPowerSyncDriver(db = db, scope = scope)
