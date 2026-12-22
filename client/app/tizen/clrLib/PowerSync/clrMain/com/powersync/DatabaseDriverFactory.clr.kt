package com.powersync

import androidx.sqlite.SQLiteConnection
import quay.sqlite.NativeSqliteConnection

private const val READ_WRITE_CREATE = 6

/** Opens SQLite databases with PowerSync's core extension; a file without a directory goes to [defaultDirectory]. */
class DatabaseDriverFactory(private val defaultDirectory: String) : PersistentConnectionFactory {
    override fun openInMemoryConnection(): SQLiteConnection = openConnection(":memory:", READ_WRITE_CREATE)

    override fun resolveDefaultDatabasePath(dbFilename: String): String = "$defaultDirectory/$dbFilename"

    override fun openConnection(path: String, openFlags: Int): SQLiteConnection {
        val connection = NativeSqliteConnection.open(path, openFlags)
        try {
            if (!connection.hasPowerSync()) {
                connection.loadExtension(checkNotNull(resolvePowerSyncLoadableExtensionPath()), "sqlite3_powersync_init")
            }
        } catch (e: Throwable) {
            connection.close()
            throw e
        }
        return connection
    }
}

/** The library beside the program. The TV app has none: its SQLite has the extension inside (eng/Sqlite.targets). */
public actual fun resolvePowerSyncLoadableExtensionPath(): String? =
    System.IO.Path.Combine(System.AppContext.BaseDirectory, "libpowersync")

private fun SQLiteConnection.hasPowerSync(): Boolean {
    val statement = prepare("SELECT 1 FROM pragma_function_list WHERE name = 'powersync_rs_version'")
    val found = statement.step()
    statement.close()
    return found
}
