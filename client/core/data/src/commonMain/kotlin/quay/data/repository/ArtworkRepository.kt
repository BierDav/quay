package quay.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import quay.data.db.LocalDatabase

/** Look up just the visible artwork through the synced path index, including hashes arriving during a download. */
class ArtworkRepository(private val database: LocalDatabase) {
    fun watchPlaceholder(path: String): Flow<String?> =
        database.watch { artwork().placeholder(path) }.distinctUntilChanged()
}
