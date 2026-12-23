package quay.data.db

import androidx.room3.Dao
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import quay.data.model.MarkerKind
import quay.data.model.VideoId

/** The parts of videos to skip, such as their intros and credits. */
@Dao
interface MarkerDao {
    /** What to skip in [videoId], in the order it comes. */
    @Query("SELECT * FROM quay_markers WHERE video_id = :videoId ORDER BY start_seconds")
    fun of(videoId: VideoId): Flow<List<MarkerEntity>>

    /** How many seconds [kind] takes in the episode nearest to [videoId]'s, of the show's others that have it. */
    @Query(
        """
        SELECT m.end_seconds - m.start_seconds
        FROM quay_videos here
        JOIN quay_episodes here_episode ON here_episode.id = here.episode_id
        JOIN quay_seasons here_season ON here_season.id = here_episode.season_id
        JOIN quay_episodes e ON e.title_id = here.title_id
        JOIN quay_seasons s ON s.id = e.season_id
        JOIN quay_videos v ON v.episode_id = e.id
        JOIN quay_markers m ON m.video_id = v.id
        WHERE here.id = :videoId AND v.id != here.id AND m.kind = :kind
        ORDER BY abs(s.number - here_season.number), abs(e.number - here_episode.number), e.number
        LIMIT 1
        """,
    )
    suspend fun nearestLength(videoId: VideoId, kind: MarkerKind): Double?
}
