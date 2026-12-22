package com.powersync.db.schema

enum class ColumnType { INTEGER, TEXT, REAL }

data class Column(val name: String, val type: ColumnType) {
    companion object {
        fun text(name: String): Column = Column(name, ColumnType.TEXT)

        fun integer(name: String): Column = Column(name, ColumnType.INTEGER)

        fun real(name: String): Column = Column(name, ColumnType.REAL)
    }
}

data class IndexedColumn(val column: String, val ascending: Boolean = true) {
    companion object {
        fun ascending(column: String): IndexedColumn = IndexedColumn(column, true)

        fun descending(column: String): IndexedColumn = IndexedColumn(column, false)
    }
}

data class Index(val name: String, val columns: List<IndexedColumn>)

/** A table with the text column `id`, which PowerSync adds, and [columns]. Writes to a [localOnly] one are never queued. */
data class Table(
    val name: String,
    val columns: List<Column>,
    val indexes: List<Index> = emptyList(),
    val localOnly: Boolean = false,
) {
    companion object {
        fun localOnly(name: String, columns: List<Column>, indexes: List<Index> = emptyList()): Table =
            Table(name, columns, indexes, localOnly = true)
    }
}

data class Schema(val tables: List<Table>) {
    constructor(vararg tables: Table) : this(tables.asList())
}
