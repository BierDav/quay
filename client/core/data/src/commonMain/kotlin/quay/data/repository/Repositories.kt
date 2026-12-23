package quay.data.repository

import androidx.paging.PagingData
import kotlinx.coroutines.flow.Flow
import quay.data.db.LocalDatabase
import quay.data.db.WatchProgress
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.model.progressSlotId
import kotlin.time.Instant

/**
 * Local-first reactive library repository backed by PowerSync + Room.
 * Every read observes SQLite directly and updates automatically when PowerSync replicates.
 */
interface LibraryRepository {
    /** The whole library, the latest added first, loaded as it is scrolled. */
    fun watchLibrary(): Flow<PagingData<TitleSummary>>

    /** The [limit] titles added last. */
    fun watchNewest(limit: Int): Flow<List<TitleSummary>>
    fun watchTitle(titleId: TitleId): Flow<TitleDetail?>
}

/**
 * Local-first reactive watch-progress repository.
 * Writes update local SQLite immediately and are queued by PowerSync for upload.
 */
interface ProgressRepository {
    fun watchProfileProgress(profileId: ProfileId): Flow<List<WatchProgress>>

    /**
     * Upserts the full watch-state snapshot for a `(profile, title, optional episode)` slot,
     * preserving `id`, `created_at`, and known `duration_seconds` while emitting a whole-slot
     * `PUT` in PowerSync's `ps_crud` queue so watch-state resets (`watched = false`) are never
     * omitted by delta diffing and offline edits merge commutatively regardless of upload order.
     *
     * @return The canonical deterministic row ID written in local SQLite.
     */
    suspend fun saveProgress(
        profileId: ProfileId,
        titleId: TitleId,
        episodeId: EpisodeId?,
        positionSeconds: Double,
        durationSeconds: Double?,
        watched: Boolean,
        now: Instant,
    ): String
}

class OfflineFirstLibraryRepository(private val database: LocalDatabase) : LibraryRepository {
    override fun watchLibrary(): Flow<PagingData<TitleSummary>> = database.pages { titles().library() }

    override fun watchNewest(limit: Int): Flow<List<TitleSummary>> = database.watch { titles().newest(limit) }

    override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = database.watch { titles().detail(titleId) }
}

class OfflineFirstProgressRepository(
    private val database: LocalDatabase,
    private val idGenerator: (ProfileId, TitleId, EpisodeId?) -> String = ::progressSlotId,
) : ProgressRepository {
    override fun watchProfileProgress(profileId: ProfileId): Flow<List<WatchProgress>> =
        database.watch { progress().ofProfile(profileId) }

    override suspend fun saveProgress(
        profileId: ProfileId,
        titleId: TitleId,
        episodeId: EpisodeId?,
        positionSeconds: Double,
        durationSeconds: Double?,
        watched: Boolean,
        now: Instant,
    ): String {
        // The slot's row keeps its ID; the fields it carries over are read by the write itself, so nothing synced in
        // between can be overwritten.
        val rowId = database.read { progress().slot(profileId, titleId, episodeId) }?.id
            ?: idGenerator(profileId, titleId, episodeId)
        database.saveProgress(rowId, profileId, titleId, episodeId, positionSeconds, durationSeconds, watched, now)
        return rowId
    }
}
