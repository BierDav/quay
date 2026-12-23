package quay.sqlite

import SQLitePCL.Batteries_V2
import SQLitePCL.raw
import SQLitePCL.sqlite3
import SQLitePCL.sqlite3_stmt
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import kotlin.clr.byref

/** One connection to SQLite. As in androidx's own driver, only one thread at a time may use it. */
class NativeSqliteConnection private constructor(private val handle: sqlite3) : SQLiteConnection {
    private var closed = false

    override fun inTransaction(): Boolean = raw.sqlite3_get_autocommit(handle) == 0

    override fun prepare(sql: String): SQLiteStatement {
        var statement: sqlite3_stmt? = null
        val result = raw.sqlite3_prepare_v2(handle, sql, byref(statement))
        if (result != raw.SQLITE_OK) throw failure(handle, result, sql)
        return NativeSqliteStatement(handle, checkNotNull(statement) { "Not a statement: $sql" }, sql)
    }

    /** Loads the SQLite extension in the library at [path], whose entry point is [entryPoint]. */
    fun loadExtension(path: String, entryPoint: String) {
        raw.sqlite3_enable_load_extension(handle, 1)
        var error: SQLitePCL.utf8z = SQLitePCL.utf8z.FromString("")
        val result = raw.sqlite3_load_extension(
            handle,
            SQLitePCL.utf8z.FromString(path),
            SQLitePCL.utf8z.FromString(entryPoint),
            byref(error),
        )
        raw.sqlite3_enable_load_extension(handle, 0)
        if (result != raw.SQLITE_OK) throw SQLiteException("Can't load $path: ${error.utf8_to_string()}")
    }

    override fun close() {
        if (closed) return
        closed = true
        raw.sqlite3_close_v2(handle)
    }

    companion object {
        /** Opens the database file at [path] (`:memory:` for none) with SQLite's `SQLITE_OPEN_…` [flags]. */
        fun open(path: String, flags: Int): NativeSqliteConnection {
            Batteries_V2.Init()
            var handle: sqlite3? = null
            val result = raw.sqlite3_open_v2(path, byref(handle), flags, null)
            val opened = checkNotNull(handle) { "SQLite has no memory left" }
            if (result != raw.SQLITE_OK) {
                val error = failure(opened, result, "opening $path")
                raw.sqlite3_close_v2(opened)
                throw error
            }
            raw.sqlite3_extended_result_codes(opened, 1)
            return NativeSqliteConnection(opened)
        }
    }
}

/** Parameters count from 1 and columns from 0, as in SQLite. */
private class NativeSqliteStatement(
    private val handle: sqlite3,
    private val statement: sqlite3_stmt,
    private val sql: String,
) : SQLiteStatement {
    private var closed = false

    override fun bindNull(index: Int) = check(raw.sqlite3_bind_null(statement, index))

    override fun bindLong(index: Int, value: Long) = check(raw.sqlite3_bind_int64(statement, index, value))

    override fun bindDouble(index: Int, value: Double) = check(raw.sqlite3_bind_double(statement, index, value))

    override fun bindText(index: Int, value: String) = check(raw.sqlite3_bind_text(statement, index, value))

    override fun bindBlob(index: Int, value: ByteArray) =
        check(raw.sqlite3_bind_blob(statement, index, System.ReadOnlySpan<UByte>(value.asUByteArray().toTypedArray())))

    override fun step(): Boolean = when (val result = raw.sqlite3_step(statement)) {
        raw.SQLITE_ROW -> true
        raw.SQLITE_DONE -> false
        else -> throw failure(handle, result, sql)
    }

    override fun getColumnCount(): Int = raw.sqlite3_column_count(statement)

    override fun getColumnName(index: Int): String = raw.sqlite3_column_name(statement, column(index)).utf8_to_string()

    override fun getColumnType(index: Int): Int = raw.sqlite3_column_type(statement, column(index))

    override fun isNull(index: Int): Boolean = getColumnType(index) == raw.SQLITE_NULL

    override fun getLong(index: Int): Long = raw.sqlite3_column_int64(statement, column(index))

    override fun getDouble(index: Int): Double = raw.sqlite3_column_double(statement, column(index))

    override fun getText(index: Int): String = raw.sqlite3_column_text(statement, column(index)).utf8_to_string()

    override fun getBlob(index: Int): ByteArray =
        raw.sqlite3_column_blob(statement, column(index)).ToArray().toUByteArray().asByteArray()

    override fun reset() = check(raw.sqlite3_reset(statement))

    override fun clearBindings() = check(raw.sqlite3_clear_bindings(statement))

    override fun close() {
        if (closed) return
        closed = true
        // Its result repeats the error step() already threw.
        raw.sqlite3_finalize(statement)
    }

    /** SQLite returns NULL for a column that doesn't exist, which would hide the mistake. */
    private fun column(index: Int): Int {
        require(index in 0 until getColumnCount()) { "No column $index in: $sql" }
        return index
    }

    private fun check(result: Int) {
        if (result != raw.SQLITE_OK) throw failure(handle, result, sql)
    }
}

private fun failure(handle: sqlite3, result: Int, sql: String): SQLiteException =
    SQLiteException("Error code: $result, message: ${raw.sqlite3_errmsg(handle).utf8_to_string()} in: $sql")
