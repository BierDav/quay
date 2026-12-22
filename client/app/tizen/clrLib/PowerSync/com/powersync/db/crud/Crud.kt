package com.powersync.db.crud

import kotlinx.serialization.json.JsonObject

enum class UpdateType {
    /** A row was inserted or replaced; the entry holds every column that isn't null. */
    PUT,

    /** A row was updated; the entry holds the columns that changed. */
    PATCH,

    DELETE,
}

/** The columns a queued write set. */
interface SqliteRow {
    val jsonValues: JsonObject
}

/** One write waiting to be uploaded. */
data class CrudEntry(
    val id: String,
    /** Counts up over all writes ever queued in this database. */
    val clientId: Int,
    val op: UpdateType,
    val table: String,
    /** The same for every write of one SQLite transaction. */
    val transactionId: Int?,
    val opData: SqliteRow?,
)

/** The writes of one SQLite transaction; call [complete] once they are uploaded, which drops them from the queue. */
data class CrudTransaction(
    val transactionId: Int?,
    val crud: List<CrudEntry>,
    val complete: suspend (writeCheckpoint: String?) -> Unit,
)
