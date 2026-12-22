package com.powersync.db.internal

import com.powersync.db.SqlCursor

/** Runs statements on the connection it was handed for. */
interface ConnectionContext {
    /** Runs [sql] and returns how many rows it changed. */
    suspend fun executeAsync(sql: String, parameters: List<Any?>? = listOf()): Long

    /** [mapper]'s value for the first row of [sql], or null when there is none. */
    suspend fun <RowType : Any> getOptionalAsync(
        sql: String,
        parameters: List<Any?>? = listOf(),
        mapper: (SqlCursor) -> RowType,
    ): RowType?
}

interface PowerSyncTransaction : ConnectionContext
