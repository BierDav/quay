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
            if (connection.isLocalOnly()) {
                connection.close()
                listOf("", "-wal", "-shm").forEach { System.IO.File.Delete(path + it) }
                return openConnection(path, openFlags)
            }
            if (!connection.has("SELECT 1 FROM pragma_function_list WHERE name = 'powersync_rs_version'")) {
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

/**
 * Whether this is a database of the TV app from before it could sync. It has plain tables where PowerSync has views, so it is
 * replaced. All else in it comes back with the first sync, but progress saved only there is lost.
 */
private fun SQLiteConnection.isLocalOnly(): Boolean = has("SELECT 1 FROM sqlite_master WHERE name = 'ps_crud'") &&
    !has("SELECT 1 FROM sqlite_master WHERE name = 'ps_migration'")

private fun SQLiteConnection.has(query: String): Boolean {
    val statement = prepare(query)
    val found = statement.step()
    statement.close()
    return found
}
