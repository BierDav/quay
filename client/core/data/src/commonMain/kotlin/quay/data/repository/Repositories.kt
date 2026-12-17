package quay.data.repository

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.data.db.QuayDatabase
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.model.WatchProgress
import quay.data.model.progressSlotId
import kotlin.time.Instant

/**
 * Local-first reactive library repository backed by PowerSync + SQLDelight.
 * Every read observes SQLite directly and updates automatically when PowerSync replicates.
 */
interface LibraryRepository {
    fun watchLibrary(): Flow<List<TitleSummary>>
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

class OfflineFirstLibraryRepository(
    private val database: QuayDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : LibraryRepository {
    override fun watchLibrary(): Flow<List<TitleSummary>> = database.titlesQueries
        .selectAllSummaries()
        .asFlow()
        .mapToList(ioDispatcher)
        .map { rows ->
            rows.map { row ->
                TitleSummary(
                    id = TitleId(row.id),
                    kind = row.kind,
                    name = row.name,
                    originalTitle = row.original_title,
                    year = row.year?.toInt(),
                    poster = row.poster,
                    backdrop = row.backdrop,
                    logo = row.logo,
                    availableCount = row.available_count.toInt(),
                    slotCount = row.slot_count.toInt(),
                )
            }
        }

    override fun watchTitle(titleId: TitleId): Flow<TitleDetail?> = database.titlesQueries
        .selectById(titleId.value)
        .asFlow()
        .mapToOneOrNull(ioDispatcher)
        .map { row ->
            row?.let {
                TitleDetail(
                    summary = TitleSummary(
                        id = TitleId(it.id),
                        kind = it.kind,
                        name = it.name,
                        originalTitle = it.original_title,
                        year = it.year?.toInt(),
                        poster = it.poster,
                        backdrop = it.backdrop,
                        logo = it.logo,
                        availableCount = it.available_count.toInt(),
                        slotCount = it.slot_count.toInt(),
                    ),
                    tmdbId = it.tmdb_id.toInt(),
                    imdbId = it.imdb_id,
                    overview = it.overview,
                    tagline = it.tagline,
                    genres = it.genres,
                    runtimeMinutes = it.runtime_minutes?.toInt(),
                    status = it.status,
                )
            }
        }
}

class OfflineFirstProgressRepository(
    private val database: QuayDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val idGenerator: (ProfileId, TitleId, EpisodeId?) -> String = ::progressSlotId,
) : ProgressRepository {
    override fun watchProfileProgress(profileId: ProfileId): Flow<List<WatchProgress>> = database.progressQueries
        .selectByProfile(profileId.value)
        .asFlow()
        .mapToList(ioDispatcher)
        .map { rows ->
            rows.map { row ->
                WatchProgress(
                    id = row.id,
                    profileId = ProfileId(row.profile_id),
                    titleId = TitleId(row.title_id),
                    episodeId = row.episode_id?.let(::EpisodeId),
                    positionSeconds = row.position_seconds,
                    durationSeconds = row.duration_seconds,
                    watched = row.watched,
                    updatedAt = row.updated_at,
                )
            }
        }

    override suspend fun saveProgress(
        profileId: ProfileId,
        titleId: TitleId,
        episodeId: EpisodeId?,
        positionSeconds: Double,
        durationSeconds: Double?,
        watched: Boolean,
        now: Instant,
    ): String = saveLock.withLock {
        val existing = database.progressQueries
            .selectSlot(
                profileId = profileId.value,
                titleId = titleId.value,
                episodeId = episodeId?.value,
            )
            .awaitAsOneOrNull()
        val rowId = existing?.id ?: idGenerator(profileId, titleId, episodeId)
        val resolvedDuration = durationSeconds ?: existing?.duration_seconds
        val resolvedDurationUpdatedAt = when {
            durationSeconds != null -> now
            existing?.duration_seconds != null -> existing.duration_updated_at ?: existing.updated_at
            else -> null
        }
        database.progressQueries.upsertProgress(
            id = rowId,
            profile_id = profileId.value,
            title_id = titleId.value,
            episode_id = episodeId?.value,
            position_seconds = positionSeconds,
            duration_seconds = resolvedDuration,
            duration_updated_at = resolvedDurationUpdatedAt,
            watched = watched,
            created_at = existing?.created_at ?: now,
            updated_at = now,
        )
        rowId
    }

    private companion object {
        /**
         * Keeps a save's read and write of a slot together. A lock and not a SQLDelight transaction: PowerSync's
         * SQLDelight driver runs every other coroutine's statement inside an open transaction on its connection, so
         * screens querying during a save shared one SQLite connection across threads (see `rejectTransactions`).
         * It is shared by all instances because callers create a repository per save.
         */
        val saveLock = Mutex()
    }
}
