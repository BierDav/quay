package quay.data.db

import androidx.room3.Dao
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow

/** The blurred previews shown until an image is there. */
@Dao
interface ArtworkDao {
    @Query(
        "SELECT blurhash FROM quay_image_placeholders WHERE path = :path " +
            "UNION ALL SELECT blurhash FROM quay_profile_image_placeholders WHERE path = :path LIMIT 1",
    )
    fun placeholder(path: String): Flow<String?>
}
