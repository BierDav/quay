package com.powersync.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.time.Instant

/** How far the database has synced with the server. */
sealed class SyncStatusData {
    abstract val connected: Boolean
    abstract val connecting: Boolean
    abstract val downloading: Boolean
    abstract val uploading: Boolean

    /** When the last complete sync ended, or null when there was none since the start. */
    abstract val lastSyncedAt: Instant?

    /** Whether there ever was a complete sync, or null while that isn't known. */
    abstract val hasSynced: Boolean?
}

/**
 * The status of [com.powersync.LocalPowerSyncDatabase]: it never connects and has never synced, and says so, so that
 * the app doesn't claim the library is up to date.
 */
class SyncStatus internal constructor() : SyncStatusData() {
    override val connected: Boolean get() = false
    override val connecting: Boolean get() = false
    override val downloading: Boolean get() = false
    override val uploading: Boolean get() = false
    override val lastSyncedAt: Instant? get() = null
    override val hasSynced: Boolean? get() = false

    /** The status now and after every change; there are none. */
    fun asFlow(): SharedFlow<SyncStatusData> = MutableStateFlow<SyncStatusData>(this).asSharedFlow()

    override fun toString(): String = "SyncStatus(local only)"
}
