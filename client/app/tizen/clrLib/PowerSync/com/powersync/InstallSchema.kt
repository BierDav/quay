package com.powersync

import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table
import quay.sqlite.SqliteSession

/** The SQL function the triggers number transactions with; it exists only on this connection. */
private const val TRANSACTION_NUMBER = "quay_transaction_number"

/**
 * Creates what [schema] needs and the database lacks. PowerSync stores rows as JSON behind views, so that it can sync
 * tables the app doesn't know yet; without sync, plain tables do the same and are faster.
 */
internal fun SqliteSession.install(schema: Schema) {
    execute("BEGIN IMMEDIATE")
    execute("CREATE TABLE IF NOT EXISTS ps_crud(id INTEGER PRIMARY KEY AUTOINCREMENT, tx_id INTEGER, data TEXT)")
    schema.tables.forEach { install(it) }
    execute("COMMIT")
    // Higher than any number still queued. sqlite_sequence remembers the last queued ID even once it is uploaded.
    val last = prepare("SELECT max(ifnull((SELECT max(tx_id) FROM ps_crud), 0), ifnull((SELECT seq FROM sqlite_sequence WHERE name = 'ps_crud'), 0))") {
        it.step()
        it.getLong(0)
    }
    numberTransactions(TRANSACTION_NUMBER, first = last + 1)
}

private fun SqliteSession.install(table: Table) {
    val name = table.name.quoted()
    val columns = table.columns.joinToString("") { ", ${it.name.quoted()} ${it.type.name}" }
    execute("CREATE TABLE IF NOT EXISTS $name(id TEXT NOT NULL PRIMARY KEY$columns)")

    // An older version of the app may have created the table. Columns the schema dropped stay, unused.
    val existing = prepare("SELECT name FROM pragma_table_info(?)") { row ->
        row.bindText(0, table.name)
        buildSet { while (row.step()) add(row.getText(0)) }
    }
    table.columns.filter { it.name !in existing }.forEach {
        execute("ALTER TABLE $name ADD COLUMN ${it.name.quoted()} ${it.type.name}")
    }

    table.indexes.forEach { index ->
        val on = index.columns.joinToString { it.column.quoted() + if (it.ascending) "" else " DESC" }
        execute("CREATE INDEX IF NOT EXISTS ${"${table.name}__${index.name}".quoted()} ON $name($on)")
    }

    // Recreated each time, since they list the columns.
    listOf("INSERT", "UPDATE", "DELETE").forEach { execute("DROP TRIGGER IF EXISTS ${"ps_${it}_${table.name}".quoted()}") }
    if (table.localOnly) return
    createTrigger(table, "INSERT", "PUT", "NEW", table.columns.values { "NEW.$it IS NOT NULL" })
    createTrigger(table, "UPDATE", "PATCH", "NEW", table.columns.values { "NEW.$it IS NOT OLD.$it" })
    createTrigger(table, "DELETE", "DELETE", "OLD", null)
}

/** Queues each [event] on [table] as [op]. INSERT OR REPLACE counts as an INSERT only. */
private fun SqliteSession.createTrigger(table: Table, event: String, op: String, row: String, values: String?) {
    val data = if (values == null) "" else ", 'data', json(($values))"
    execute(
        "CREATE TRIGGER ${"ps_${event}_${table.name}".quoted()} AFTER $event ON ${table.name.quoted()} BEGIN " +
            "INSERT INTO ps_crud(tx_id, data) VALUES ($TRANSACTION_NUMBER(), " +
            "json_object('op', '$op', 'type', ${table.name.literal()}, 'id', $row.id$data)); END",
    )
}

/** A query for a JSON object of the new values of the columns that meet [condition]. */
private fun List<Column>.values(condition: (String) -> String): String = joinToString(
    separator = " UNION ALL ",
    prefix = "SELECT json_group_object(k, v) FROM (",
    postfix = ")",
) { "SELECT ${it.name.literal()} AS k, NEW.${it.name.quoted()} AS v WHERE ${condition(it.name.quoted())}" }

private fun String.quoted() = "\"" + replace("\"", "\"\"") + "\""

private fun String.literal() = "'" + replace("'", "''") + "'"
