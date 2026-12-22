package quay.sqlite

import Microsoft.Data.Sqlite.SqliteException
import SQLitePCL.raw
import SQLitePCL.sqlite3
import SQLitePCL.sqlite3_stmt
import kotlin.clr.byref

/** The connection, for as long as [SqliteDatabase.use] lends it. */
class SqliteSession internal constructor(private val handle: sqlite3) {
    /** Whether a `BEGIN` is still open. */
    val inTransaction: Boolean get() = raw.sqlite3_get_autocommit(handle) == 0

    /** Prepares [sql], a single statement, and hands it to [block]. */
    inline fun <T> prepare(sql: String, block: (SqliteStatement) -> T): T {
        val statement = compile(sql)
        // Not `try { return ... }`: inlined into a lambda, DotKt 0.9.41 casts that to what the function around the lambda
        // returns, which fails at run time.
        val result = try {
            block(statement)
        } finally {
            statement.close()
        }
        return result
    }

    @PublishedApi
    internal fun compile(sql: String): SqliteStatement {
        var statement: sqlite3_stmt? = null
        val result = raw.sqlite3_prepare_v2(handle, sql, byref(statement))
        if (result != raw.SQLITE_OK) throw failure(handle, result, sql)
        return SqliteStatement(handle, checkNotNull(statement) { "Not a statement: $sql" }, sql)
    }

    /** Runs [sql] to its end and returns how many rows it changed. */
    fun execute(sql: String, bind: (SqliteStatement) -> Unit = {}): Long {
        val before = raw.sqlite3_total_changes(handle)
        prepare(sql) { statement ->
            bind(statement)
            while (statement.step()) {
                // A statement such as INSERT ... RETURNING only finishes once its rows are read.
            }
        }
        // sqlite3_changes() keeps the count of the last write when the statement wrote nothing.
        return if (raw.sqlite3_total_changes(handle) == before) 0 else raw.sqlite3_changes(handle).toLong()
    }

    /** Calls [written] with the table of every row that changes, and [rolledBack] when a transaction is undone. */
    internal fun onWrite(written: (String) -> Unit, rolledBack: () -> Unit) {
        raw.sqlite3_update_hook(handle, { _: Any?, _: Int, _: String?, table: String?, _: Long ->
            if (table != null) written(table)
        }, null)
        raw.sqlite3_rollback_hook(handle, { _: Any? -> rolledBack() }, null)
    }

    /**
     * Defines the SQL function [name], which returns [first] during the next transaction that writes and one more in
     * each after it, so triggers can tell which rows were written together.
     */
    fun numberTransactions(name: String, first: Long) {
        var number = first
        raw.sqlite3_create_function(handle, name, 0, null) { context, _, _ -> raw.sqlite3_result_int64(context, number) }
        raw.sqlite3_commit_hook(handle, { _: Any? ->
            number++
            0
        }, null)
    }
}

/** A prepared statement and, once stepped, its current row. Parameters and columns both count from 0. */
class SqliteStatement internal constructor(
    private val handle: sqlite3,
    private val statement: sqlite3_stmt,
    private val sql: String,
) {
    fun bindNull(index: Int) = check(raw.sqlite3_bind_null(statement, index + 1))

    fun bindLong(index: Int, value: Long) = check(raw.sqlite3_bind_int64(statement, index + 1, value))

    fun bindDouble(index: Int, value: Double) = check(raw.sqlite3_bind_double(statement, index + 1, value))

    fun bindText(index: Int, value: String) = check(raw.sqlite3_bind_text(statement, index + 1, value))

    fun bindBlob(index: Int, value: ByteArray) =
        check(raw.sqlite3_bind_blob(statement, index + 1, System.ReadOnlySpan<UByte>(value.asUByteArray().toTypedArray())))

    /** Moves to the next row; false when there is none. */
    fun step(): Boolean = when (val result = raw.sqlite3_step(statement)) {
        raw.SQLITE_ROW -> true
        raw.SQLITE_DONE -> false
        else -> throw failure(handle, result, sql)
    }

    val columnCount: Int get() = raw.sqlite3_column_count(statement)

    fun columnName(index: Int): String = raw.sqlite3_column_name(statement, index).utf8_to_string()

    fun isNull(index: Int): Boolean = raw.sqlite3_column_type(statement, index) == raw.SQLITE_NULL

    fun getLong(index: Int): Long = raw.sqlite3_column_int64(statement, index)

    fun getDouble(index: Int): Double = raw.sqlite3_column_double(statement, index)

    fun getText(index: Int): String = raw.sqlite3_column_text(statement, index).utf8_to_string()

    fun getBlob(index: Int): ByteArray = raw.sqlite3_column_blob(statement, index).ToArray().toUByteArray().asByteArray()

    @PublishedApi
    internal fun close() {
        // Its result repeats the error step() already threw.
        raw.sqlite3_finalize(statement)
    }

    private fun check(result: Int) {
        if (result != raw.SQLITE_OK) throw failure(handle, result, sql)
    }
}

private fun failure(handle: sqlite3, result: Int, sql: String): SqliteException = SqliteException(
    "SQLite error $result: ${raw.sqlite3_errmsg(handle).utf8_to_string()} in: $sql",
    result and 0xff,
    raw.sqlite3_extended_errcode(handle),
)
