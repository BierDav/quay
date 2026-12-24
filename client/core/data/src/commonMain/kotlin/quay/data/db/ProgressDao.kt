package quay.data.db

import androidx.room3.Dao
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleId

private const val SLOT = "SELECT * FROM quay_progress WHERE profile_id = :profileId AND title_id = :titleId " +
    "AND episode_id IS :episodeId ORDER BY updated_at DESC, id DESC LIMIT 1"

/** How far each profile watched. Written by [LocalDatabase.saveProgress] alone. */
@Dao
interface ProgressDao {
    /** Everything the profile watched, the latest first. */
    @Query("SELECT * FROM quay_progress WHERE profile_id = :profileId ORDER BY updated_at DESC, id DESC")
    fun ofProfile(profileId: ProfileId): Flow<List<WatchProgress>>

    @Query("SELECT * FROM quay_progress WHERE profile_id = :profileId AND title_id = :titleId")
    fun watchTitle(profileId: ProfileId, titleId: TitleId): Flow<List<WatchProgress>>

    @Query("SELECT * FROM quay_progress WHERE profile_id = :profileId AND title_id = :titleId")
    suspend fun ofTitle(profileId: ProfileId, titleId: TitleId): List<WatchProgress>

    /** One film's or episode's progress; a film has no [episodeId]. */
    @Query(SLOT)
    fun watchSlot(profileId: ProfileId, titleId: TitleId, episodeId: EpisodeId?): Flow<WatchProgress?>

    @Query(SLOT)
    suspend fun slot(profileId: ProfileId, titleId: TitleId, episodeId: EpisodeId?): WatchProgress?
}
