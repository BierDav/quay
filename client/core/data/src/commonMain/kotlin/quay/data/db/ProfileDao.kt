package quay.data.db

import androidx.room3.Dao
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow
import quay.data.model.ProfileId

/** The profile's settings, as the server has them. */
@Dao
interface ProfileDao {
    @Query("SELECT * FROM quay_profiles WHERE id = :profileId")
    fun watch(profileId: ProfileId): Flow<ProfileEntity?>

    @Query("SELECT * FROM quay_profiles WHERE id = :profileId")
    suspend fun get(profileId: ProfileId): ProfileEntity?
}
