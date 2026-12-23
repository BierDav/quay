package quay.data.db

import com.powersync.PowerSyncDatabase

/**
 * A Room table that follows the rows PowerSync keeps as JSON in [source], in the same file.
 *
 * PowerSync's own tables stay the only place data lives: every synced row and every queued write is there, just as in
 * the app versions before Room, so going back to one of those loses nothing. Triggers copy each change into the Room
 * table within the transaction that makes it, whoever makes it: a sync, a local write or a sign-out.
 *
 * @property values the SQL of each of [columns], reading from the row alias passed in, such as `new.`.
 */
internal class LocalTable(
    val name: String,
    val source: String,
    private val columns: List<String>,
    private val values: (row: String) -> List<String>,
) {
    /** The rows this table has to hold. */
    val rows: String = "SELECT ${values("source.").joinToString()} FROM $source AS source"

    /** Copies them all. */
    val fill: String = "INSERT INTO $name (${columns.joinToString()}) $rows"

    /** What copies the changes from then on, by trigger name. */
    val triggers: Map<String, String> = run {
        val upsert = "INSERT INTO $name (${columns.joinToString()}) VALUES (${values("new.").joinToString()}) " +
            "ON CONFLICT(id) DO UPDATE SET " +
            columns.filter { it != "id" }.joinToString { "$it = excluded.$it" }
        mapOf(
            "INSERT" to upsert,
            "UPDATE" to upsert,
            "DELETE" to "DELETE FROM $name WHERE id = old.id",
        ).entries.associate { (change, copy) ->
            val trigger = "$name$TRIGGER_INFIX${change.lowercase()}"
            trigger to "CREATE TRIGGER $trigger AFTER $change ON $source BEGIN $copy; END"
        }
    }
}

private const val TRIGGER_INFIX = "_follows_"

/** The triggers of [LocalTable]s in a database, this app version's or another's. */
internal const val SELECT_TRIGGERS =
    "SELECT name, sql FROM sqlite_master WHERE type = 'trigger' AND name GLOB 'quay_*$TRIGGER_INFIX*'"

/**
 * Makes these tables follow PowerSync's rows, if they don't already.
 *
 * A table's triggers are created in the transaction that fills it, so as long as they are there, unchanged, it holds
 * what PowerSync holds. They are missing on the first start after an update to Room and whenever Room created its
 * tables anew, and gone with PowerSync's table if an app version without them created that one anew. Then all tables
 * are filled again, from rows already on the device. Killed halfway, the next start begins from the same place.
 */
internal suspend fun List<LocalTable>.follow(powerSync: PowerSyncDatabase) {
    val wanted = flatMap { it.triggers.entries }.associate { it.toPair() }
    val installed = powerSync.getAll(SELECT_TRIGGERS) { it.getString(0)!! to it.getString(1)!! }.toMap()
    if (installed == wanted) return
    powerSync.writeTransactionAsync { transaction ->
        // Another browser tab may be doing the same: this waits for it, and then does it once more.
        forEach { table ->
            transaction.executeAsync("DELETE FROM ${table.name}", null)
            transaction.executeAsync(table.fill, null)
        }
        (installed.keys + wanted.keys).forEach { transaction.executeAsync("DROP TRIGGER IF EXISTS $it", null) }
        wanted.values.forEach { transaction.executeAsync(it, null) }
    }
}
