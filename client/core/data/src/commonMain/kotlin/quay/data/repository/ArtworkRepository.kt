package quay.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import quay.data.db.QuayDatabase

/** Look up just the visible artwork through the synced path index, including hashes arriving during a download. */
class ArtworkRepository(private val database: QuayDatabase, private val dispatcher: CoroutineDispatcher) {
    fun watchPlaceholder(path: String): Flow<String?> = database.artworkQueries.selectPlaceholder(path)
        .asFlow()
        .mapToOneOrNull(dispatcher)
        .map { it?.blurhash }
        .distinctUntilChanged()
}
