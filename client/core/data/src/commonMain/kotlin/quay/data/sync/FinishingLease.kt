package quay.data.sync

import androidx.sqlite.SQLiteStatement
import com.powersync.db.driver.SQLiteConnectionLease
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A [lease] that finishes every statement it has begun, also for a coroutine that is cancelled meanwhile.
 *
 * PowerSync's web driver (1.16.3) doesn't: its worker runs the statement, but the result is dropped, and with it
 * whether a transaction is open. After a BEGIN nobody ends that transaction then. No other can begin in this browser
 * tab, and whatever is written goes into it and is gone with the tab.
 */
internal class FinishingLease(private val lease: SQLiteConnectionLease) : SQLiteConnectionLease by lease {
    override suspend fun <R> usePreparedAsync(sql: String, block: suspend (SQLiteStatement) -> R): R =
        withContext(NonCancellable) { lease.usePreparedAsync(sql, block) }

    override suspend fun execSQL(sql: String) = withContext(NonCancellable) { lease.execSQL(sql) }
}
