package com.powersync

/** What PowerSync's SDK throws. This façade never does: a query on a closed database is cancelled (SqliteDatabase). */
class PowerSyncException(message: String, cause: Throwable) : RuntimeException(message, cause)
