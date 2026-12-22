package com.powersync

import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.db.SqlCursor
import com.powersync.db.crud.CrudTransaction
import com.powersync.db.internal.PowerSyncTransaction
import com.powersync.sync.SyncOptions
import com.powersync.sync.SyncStatus

/** A local database whose writes are queued for upload. */
interface PowerSyncDatabase {
    /** Whether the database is connected and has synced, now and as it changes. */
    val currentStatus: SyncStatus

    /** Starts syncing with [connector]. */
    suspend fun connect(connector: PowerSyncBackendConnector, options: SyncOptions = SyncOptions())

    /** Stops syncing; the data and the queue stay. */
    suspend fun disconnect()

    /** The oldest transaction still to be uploaded, or null when there is none. */
    suspend fun getNextCrudTransaction(): CrudTransaction?

    /** Runs [sql] and returns how many rows it changed. */
    suspend fun execute(sql: String, parameters: List<Any?>? = listOf()): Long

    /** [mapper]'s value for the first row of [sql], or null when there is none. */
    suspend fun <RowType : Any> getOptional(
        sql: String,
        parameters: List<Any?>? = listOf(),
        mapper: (SqlCursor) -> RowType,
    ): RowType?

    /** Runs [callback] in a transaction that is committed when it returns and rolled back when it throws. */
    suspend fun <R> writeTransactionAsync(callback: suspend (tx: PowerSyncTransaction) -> R): R

    suspend fun close()
}
