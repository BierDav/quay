package quay.data.db

import androidx.room3.Dao
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import quay.data.model.CatalogKey
import quay.data.model.ProfileId
import quay.data.model.TitleId

/** What each profile put on its watchlist, marked as watched and rated. The server writes it; sync brings it back. */
@Dao
interface PreferenceDao {
    @Query("SELECT * FROM quay_title_preferences WHERE profile_id = :profileId")
    fun ofProfile(profileId: ProfileId): Flow<List<TitlePreferenceEntity>>

    @Query("SELECT * FROM quay_title_preferences WHERE profile_id = :profileId AND title_id = :titleId LIMIT 1")
    fun ofTitle(profileId: ProfileId, titleId: TitleId): Flow<TitlePreferenceEntity?>

    /** The titles the profile gave a thumbs down. */
    @Query(
        "SELECT t.id, t.kind, t.tmdb_id AS tmdbId FROM quay_title_preferences p " +
            "JOIN quay_titles t ON t.id = p.title_id WHERE p.profile_id = :profileId AND p.rating = -1",
    )
    fun disliked(profileId: ProfileId): Flow<List<CatalogKey>>
}
