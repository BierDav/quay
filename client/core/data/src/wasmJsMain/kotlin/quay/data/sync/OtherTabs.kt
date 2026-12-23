package quay.data.sync

import androidx.room3.useWriterConnection
import quay.data.db.QuayDatabase

/** The browser's own way for the tabs of one site to talk to each other. */
private external class BroadcastChannel(name: String) {
    var onmessage: (() -> Unit)?
    fun postMessage(message: JsAny?)
    fun close()
}

/**
 * The other tabs with the same [database] open. Each has a connection of its own to the file, and a connection hears
 * only of its own changes, so a tab that changed something says so here, and [onChange] runs in all the others.
 */
internal class OtherTabs(database: String, onChange: () -> Unit) {
    private val channel = BroadcastChannel("quay changed $database").also { it.onmessage = onChange }

    /** Tells them that this tab changed the database. */
    fun changed() = channel.postMessage(null)

    fun close() = channel.close()
}

/**
 * Has Room look again at every table someone watches, for a change its triggers can't see. They would note a changed
 * table in this list of theirs, which [WorkerConnection] knows too. Room reads the list after each use of its writer.
 */
internal suspend fun QuayDatabase.refreshAll() {
    useWriterConnection { connection ->
        connection.usePrepared("UPDATE ${ROOM_TRACKING}log SET invalidated = 1") { it.step() }
    }
}
