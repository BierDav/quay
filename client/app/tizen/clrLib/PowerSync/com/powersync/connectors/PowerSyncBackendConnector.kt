package com.powersync.connectors

import com.powersync.PowerSyncDatabase

data class PowerSyncCredentials(val endpoint: String, val token: String)

/** How an app authenticates with PowerSync and uploads the writes queued on the device. */
abstract class PowerSyncBackendConnector {
    abstract suspend fun fetchCredentials(): PowerSyncCredentials?

    abstract suspend fun uploadData(database: PowerSyncDatabase)
}
