package quay.data.db

import androidx.paging.PagingSource
import androidx.room3.Dao
import androidx.room3.DaoReturnTypeConverters
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.paging.PagingSourceDaoReturnTypeConverter
import kotlinx.coroutines.flow.Flow
import quay.data.model.CatalogKey
import quay.data.model.EpisodeId
import quay.data.model.FoundTitle
import quay.data.model.PlayableVideo
import quay.data.model.ProfileId
import quay.data.model.ShowEpisode
import quay.data.model.StartedTitle
import quay.data.model.StoredVideo
import quay.data.model.TitleArtwork
import quay.data.model.TitleDetail
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.model.VideoDetail
import quay.data.model.VideoId

private const val SHOW_EPISODES =
    "SELECT * FROM quay_show_episodes WHERE titleId = :titleId ORDER BY seasonNumber, episodeNumber, id"

private const val PLAYABLE_VIDEOS = """
    SELECT v.id, v.episode_id AS episodeId, s.number AS seasonNumber, e.number AS episodeNumber,
        e.name AS episodeName, 0 AS live
    FROM quay_videos v
    LEFT JOIN quay_episodes e ON e.id = v.episode_id
    LEFT JOIN quay_seasons s ON s.id = e.season_id
    WHERE v.title_id = :titleId AND v.state = 'ready'
    ORDER BY seasonNumber, episodeNumber, v.id"""

/** The library's titles, their episodes and videos. */
@Dao
@DaoReturnTypeConverters(PagingSourceDaoReturnTypeConverter::class)
interface TitleDao {
    /** The whole library, the latest added first. */
    @Query(
        "SELECT s.* FROM quay_titles t JOIN quay_title_summaries s ON s.id = t.id ORDER BY t.added_at DESC, t.id DESC",
    )
    fun library(): PagingSource<Int, TitleSummary>

    /** The [limit] titles added last. */
    @Query(
        "SELECT s.* FROM quay_titles t JOIN quay_title_summaries s ON s.id = t.id " +
            "ORDER BY t.added_at DESC, t.id DESC LIMIT :limit",
    )
    fun newest(limit: Int): Flow<List<TitleSummary>>

    /** The titles on a profile's watchlist, the latest added first. */
    @Query(
        "SELECT s.* FROM quay_title_preferences p JOIN quay_titles t ON t.id = p.title_id " +
            "JOIN quay_title_summaries s ON s.id = t.id " +
            "WHERE p.profile_id = :profileId AND p.watchlisted ORDER BY t.added_at DESC, t.id DESC",
    )
    fun watchlist(profileId: ProfileId): PagingSource<Int, TitleSummary>

    /** How many titles come before [titleId] in [library], if it is there. */
    @Query(
        "SELECT (SELECT count(*) FROM quay_titles t WHERE (t.added_at, t.id) > (this.added_at, this.id)) " +
            "FROM quay_titles this WHERE this.id = :titleId",
    )
    suspend fun placeInLibrary(titleId: TitleId): Int?

    /** How many titles come before [titleId] in [watchlist], if it is there. */
    @Query(
        "SELECT (SELECT count(*) FROM quay_title_preferences p JOIN quay_titles t ON t.id = p.title_id " +
            "WHERE p.profile_id = :profileId AND p.watchlisted AND (t.added_at, t.id) > (this.added_at, this.id)) " +
            "FROM quay_titles this WHERE this.id = :titleId AND EXISTS (SELECT 1 FROM quay_title_preferences p " +
            "WHERE p.profile_id = :profileId AND p.watchlisted AND p.title_id = this.id)",
    )
    suspend fun placeInWatchlist(profileId: ProfileId, titleId: TitleId): Int?

    @Query(
        "SELECT s.*, t.tmdb_id AS tmdbId, t.imdb_id AS imdbId, t.overview, t.tagline, t.genres, " +
            "t.runtime_minutes AS runtimeMinutes, t.status " +
            "FROM quay_titles t JOIN quay_title_summaries s ON s.id = t.id WHERE t.id = :titleId",
    )
    fun detail(titleId: TitleId): Flow<TitleDetail?>

    @Query("SELECT EXISTS (SELECT 1 FROM quay_titles WHERE id = :titleId)")
    suspend fun has(titleId: TitleId): Boolean

    @Query("SELECT id, kind, tmdb_id AS tmdbId FROM quay_titles")
    fun catalogKeys(): Flow<List<CatalogKey>>

    @Query(PLAYABLE_VIDEOS)
    fun watchPlayableVideos(titleId: TitleId): Flow<List<PlayableVideo>>

    @Query(PLAYABLE_VIDEOS)
    suspend fun playableVideos(titleId: TitleId): List<PlayableVideo>

    /** What the title's ready videos are made of and take, a show's in the order of its episodes. */
    @Query(
        "SELECT s.number AS season, v.video AS picture, v.audio, v.subtitles, v.storage, " +
            "v.size_bytes AS uploadedBytes, v.duration_seconds AS seconds " +
            "FROM quay_videos v " +
            "LEFT JOIN quay_episodes e ON e.id = v.episode_id " +
            "LEFT JOIN quay_seasons s ON s.id = e.season_id " +
            "WHERE v.title_id = :titleId AND v.state = 'ready' " +
            "ORDER BY s.number, e.number, v.id",
    )
    fun storedVideos(titleId: TitleId): Flow<List<StoredVideo>>

    @Query(SHOW_EPISODES)
    fun watchEpisodes(titleId: TitleId): Flow<List<ShowEpisode>>

    @Query(SHOW_EPISODES)
    suspend fun episodes(titleId: TitleId): List<ShowEpisode>

    /** The titles the profile watched some of, in no particular order. */
    @Transaction
    @Query(
        "SELECT * FROM quay_title_summaries " +
            "WHERE id IN (SELECT title_id FROM quay_progress WHERE profile_id = :profileId)",
    )
    fun started(profileId: ProfileId): Flow<List<StartedTitle>>

    @Query(
        """
        SELECT v.id, t.id AS titleId, t.name AS titleName, t.original_title AS originalTitle, t.backdrop, t.poster,
            e.id AS episodeId, s.number AS seasonNumber, e.number AS episodeNumber, e.name AS episodeName, e.still,
            v.video
        FROM quay_videos v
        JOIN quay_titles t ON t.id = v.title_id
        LEFT JOIN quay_episodes e ON e.id = v.episode_id
        LEFT JOIN quay_seasons s ON s.id = e.season_id
        WHERE v.id = :videoId
        """,
    )
    suspend fun video(videoId: VideoId): VideoDetail?

    /**
     * The artwork of what plays on a device, by its title: the video's own row syncs only once it is ready, and goes
     * when a new one replaces it, while a device may well play it.
     */
    @Query(
        "SELECT t.backdrop, e.still FROM quay_titles t " +
            "LEFT JOIN quay_episodes e ON e.title_id = t.id AND e.id = :episodeId WHERE t.id = :titleId",
    )
    fun artwork(titleId: TitleId, episodeId: EpisodeId?): Flow<TitleArtwork?>

    /** See [LocalDatabase.searchTitles]. */
    @Query(
        "SELECT s.*, t.tmdb_id AS tmdbId FROM quay_titles_search f JOIN quay_titles t ON t.rowid = f.rowid " +
            "JOIN quay_title_summaries s ON s.id = t.id " +
            "WHERE quay_titles_search MATCH :match ORDER BY rank LIMIT :limit",
    )
    suspend fun search(match: String, limit: Int): List<FoundTitle>
}
