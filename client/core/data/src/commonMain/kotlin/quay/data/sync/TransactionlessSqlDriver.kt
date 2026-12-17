package quay.data.sync

import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver

/**
 * Refuses SQLDelight transactions on a PowerSync driver.
 *
 * PowerSync's SQLDelight driver keeps the open transaction in one field for the whole driver, so while one coroutine
 * holds a transaction, every other coroutine's query runs on that transaction's connection without the write lock.
 * Bundled SQLite is built multi-threaded (`THREADSAFE=2`), so two threads then prepare statements on one connection
 * at once: that surfaced as "view videos is circularly defined" (one thread saw the other halfway through working out
 * the view's columns) or a crash inside SQLite. Group writes with a lock, or use `PowerSyncDatabase.writeTransaction`.
 */
internal fun SqlDriver.rejectTransactions(): SqlDriver = TransactionlessSqlDriver(this)

private class TransactionlessSqlDriver(private val driver: SqlDriver) : SqlDriver by driver {
    override fun newTransaction(): QueryResult<Transacter.Transaction> = throw UnsupportedOperationException(
        "SQLDelight transactions share PowerSync's connection with every other query; " +
            "use PowerSyncDatabase.writeTransaction or a lock instead",
    )
}
