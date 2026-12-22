package quay.data.sync

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.powersync.PowerSyncException
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile

/**
 * Cancels a query made once this driver is closed, instead of failing it.
 *
 * Signing out and adding a profile close the database while its pages are still on screen. A row synced just before
 * makes them ask again, and PowerSync's error for that would end the app. Writes still fail.
 */
internal fun SqlDriver.cancelQueriesOnceClosed(): SqlDriver = ClosableSqlDriver(this)

private class ClosableSqlDriver(private val driver: SqlDriver) : SqlDriver by driver {
    @Volatile private var closed = false

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        val result = driver.executeQuery(identifier, sql, mapper, parameters, binders)
        return QueryResult.AsyncValue {
            try {
                result.await()
            } catch (failure: PowerSyncException) {
                throw if (closed) CancellationException("The profile's database is closed", failure) else failure
            }
        }
    }

    override fun close() {
        closed = true
        driver.close()
    }
}
