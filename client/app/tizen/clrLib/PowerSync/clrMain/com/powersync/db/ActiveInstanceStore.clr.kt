package com.powersync.db

/** As on the JVM: a database is only let go by closing it. */
internal actual fun disposeWhenDeallocated(resource: ActiveDatabaseResource): Any = object {}
