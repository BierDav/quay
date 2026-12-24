package quay.data.sync

import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteStatement

/**
 * [query], which finds [columns] values a row, with each whole number that needs more than 32 bits as text, for
 * [getExactLong].
 *
 * PowerSync's web driver (1.16.3) cuts every whole number it reads to 32 bits, such as a time in milliseconds or the
 * size of a film. By then the rest is lost, but text it leaves as it is. Room reads its pages through a query around
 * the query too, so the rows keep their order.
 */
internal fun withExactLongs(query: String, columns: Int): String {
    val names = List(columns) { "c$it" }
    val values = names.joinToString {
        "iif(typeof($it) = 'integer' AND $it NOT BETWEEN ${Int.MIN_VALUE} AND ${Int.MAX_VALUE}, CAST($it AS TEXT), $it)"
    }
    return "WITH found(${names.joinToString()}) AS ($query) SELECT $values FROM found"
}

/** The whole number at [index] of a row that [withExactLongs] found. */
internal fun SQLiteStatement.getExactLong(index: Int): Long =
    if (getColumnType(index) == SQLITE_DATA_TEXT) getText(index).toLong() else getLong(index)
