package quay.data.db

import androidx.room3.Dao
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import quay.data.model.MarkerKind
import quay.data.model.VideoId

/** Where a video's intro and credits are. */
@Dao
interface MarkerDao {
    @Query("SELECT * FROM quay_markers WHERE video_id = :videoId AND kind = :kind LIMIT 1")
    fun marker(videoId: VideoId, kind: MarkerKind): Flow<MarkerEntity?>
}
