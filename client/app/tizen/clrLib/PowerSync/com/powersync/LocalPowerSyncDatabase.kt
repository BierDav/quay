package com.powersync

import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.db.SqlCursor
import com.powersync.db.crud.CrudEntry
import com.powersync.db.crud.CrudTransaction
import com.powersync.db.crud.SqliteRow
import com.powersync.db.crud.UpdateType
import com.powersync.db.internal.PowerSyncTransaction
import com.powersync.db.schema.Schema
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import quay.sqlite.SqliteDatabase
import quay.sqlite.SqliteSession
import quay.sqlite.SqliteStatement

/**
 * A [PowerSyncDatabase] that never syncs: it keeps the tables of [schema] in the SQLite file at [path] and queues what
 * is written to them in `ps_crud`, as PowerSync does. [connect] therefore changes nothing; the queue can still be
 * uploaded by hand with [getNextCrudTransaction].
 */
class LocalPowerSyncDatabase(path: String, schema: Schema) : PowerSyncDatabase {
    /** The connection behind it, for a SQLDelight driver to share. */
    val sqlite: SqliteDatabase = SqliteDatabase(path) { it.install(schema) }

    override val currentStatus: SyncStatus = SyncStatus()

    override suspend fun connect(connector: PowerSyncBackendConnector, options: SyncOptions) = Unit

    override suspend fun disconnect() = Unit

    override suspend fun getNextCrudTransaction(): CrudTransaction? {
        val entries = sqlite.use { session ->
            session.prepare(
                "SELECT id, tx_id, data FROM ps_crud WHERE tx_id = (SELECT tx_id FROM ps_crud ORDER BY id LIMIT 1) ORDER BY id",
            ) { row ->
                buildList {
                    while (row.step()) add(crudEntry(row.getLong(0).toInt(), row.getLong(1).toInt(), row.getText(2)))
                }
            }
        }
        val last = entries.lastOrNull() ?: return null
        return CrudTransaction(last.transactionId, entries) {
            execute("DELETE FROM ps_crud WHERE id <= ?", listOf(last.clientId))
        }
    }

    override suspend fun execute(sql: String, parameters: List<Any?>?): Long =
        sqlite.use { it.execute(sql, parameters) }

    override suspend fun <RowType : Any> getOptional(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): RowType? {
        // Through Any: DotKt 0.9.41 stops with "Unconsumed lowering fact on BirCallInstance" when the lambda here
        // returns the row as RowType.
        val untyped: (SqlCursor) -> Any = mapper
        var row: Any? = null
        sqlite.use { row = it.first(sql, parameters, untyped) }
        @Suppress("UNCHECKED_CAST")
        return row as RowType?
    }

    override suspend fun <R> writeTransactionAsync(callback: suspend (tx: PowerSyncTransaction) -> R): R =
        sqlite.use { session ->
            check(!session.inTransaction) { "Already in a transaction" }
            session.execute("BEGIN IMMEDIATE")
            // When the callback throws, SqliteDatabase.use rolls back what it left open.
            callback(Transaction(session)).also { session.execute("COMMIT") }
        }

    override suspend fun close() = sqlite.close()
}

private class Transaction(private val session: SqliteSession) : PowerSyncTransaction {
    override suspend fun executeAsync(sql: String, parameters: List<Any?>?): Long = session.execute(sql, parameters)

    override suspend fun <RowType : Any> getOptionalAsync(
        sql: String,
        parameters: List<Any?>?,
        mapper: (SqlCursor) -> RowType,
    ): RowType? = session.first(sql, parameters, mapper)
}

private fun SqliteSession.execute(sql: String, parameters: List<Any?>?): Long = execute(sql) { it.bindAll(parameters) }

private fun <T : Any> SqliteSession.first(sql: String, parameters: List<Any?>?, mapper: (SqlCursor) -> T): T? =
    prepare(sql) { statement ->
        statement.bindAll(parameters)
        if (statement.step()) mapper(Row(statement)) else null
    }

private fun SqliteStatement.bindAll(parameters: List<Any?>?) {
    parameters?.forEachIndexed { index, value ->
        when (value) {
            null -> bindNull(index)
            is Boolean -> bindLong(index, if (value) 1L else 0L)
            is String -> bindText(index, value)
            is Long -> bindLong(index, value)
            is Int -> bindLong(index, value.toLong())
            is Double -> bindDouble(index, value)
            is ByteArray -> bindBlob(index, value)
            else -> throw IllegalArgumentException("Parameter $index has a type SQLite can't store: $value")
        }
    }
}

private class Row(private val statement: SqliteStatement) : SqlCursor {
    override fun getBoolean(index: Int): Boolean? = if (statement.isNull(index)) null else statement.getLong(index) != 0L

    override fun getBytes(index: Int): ByteArray? = if (statement.isNull(index)) null else statement.getBlob(index)

    override fun getDouble(index: Int): Double? = if (statement.isNull(index)) null else statement.getDouble(index)

    override fun getLong(index: Int): Long? = if (statement.isNull(index)) null else statement.getLong(index)

    override fun getString(index: Int): String? = if (statement.isNull(index)) null else statement.getText(index)
}

private fun crudEntry(clientId: Int, transactionId: Int, json: String): CrudEntry {
    val entry = Json.parseToJsonElement(json).jsonObject
    return CrudEntry(
        id = entry.getValue("id").jsonPrimitive.content,
        clientId = clientId,
        op = UpdateType.valueOf(entry.getValue("op").jsonPrimitive.content),
        table = entry.getValue("type").jsonPrimitive.content,
        transactionId = transactionId,
        opData = entry["data"]?.jsonObject?.let(::JsonRow),
    )
}

private class JsonRow(override val jsonValues: JsonObject) : SqliteRow {
    override fun toString(): String = jsonValues.toString()
}
