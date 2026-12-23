package quay.data.sync

import androidx.sqlite.SQLiteStatement
import com.powersync.db.driver.SQLiteConnectionLease
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A [lease] of a connection that never leaves a transaction open, and ends one it finds.
 *
 * It finishes every statement it has begun, also for a coroutine that is cancelled meanwhile. PowerSync's web driver
 * (1.16.3) doesn't: its worker runs the statement, but the result is dropped, and with it whether a transaction is
 * open. After a BEGIN nobody ends that transaction then. No other can begin in this browser tab, and whatever is
 * written goes into it and is gone with the tab.
 *
 * Some browsers have all tabs share one connection, and a tab closed in the middle of a transaction leaves it to the
 * others. Only one lease at a time has the connection, so a transaction that is open before its first statement is
 * such a leftover. The lease rolls it back, as closing the tab does in other browsers, and runs its statement again.
 */
internal class FinishingLease(private val lease: SQLiteConnectionLease) : SQLiteConnectionLease by lease {
    private var used = false

    override suspend fun <R> usePreparedAsync(sql: String, block: suspend (SQLiteStatement) -> R): R =
        finish(sql) { lease.usePreparedAsync(sql, block) }

    override suspend fun execSQL(sql: String) = finish(sql) { lease.execSQL(sql) }

    private suspend fun <R> finish(sql: String, run: suspend () -> R): R = withContext(NonCancellable) {
        val first = !used
        used = true
        val result = runCatching { run() }
        // In a leftover, a BEGIN fails, and anything else runs or may fail for what is in there.
        val leftover = first && (result.isFailure || (!sql.isBegin() && lease.isInTransaction()))
        if (leftover && runCatching { lease.execSQL("ROLLBACK") }.isSuccess) run() else result.getOrThrow()
    }
}

internal fun String.isBegin(): Boolean = startsWith("BEGIN", ignoreCase = true)
