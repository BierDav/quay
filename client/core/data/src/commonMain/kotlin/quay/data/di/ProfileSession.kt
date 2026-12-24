package quay.data.di

import quay.data.db.LocalDatabase
import quay.data.model.ProfileId

/**
 * Active per-profile data scope owning the profile's isolated [LocalDatabase].
 * Switching or signing out a profile closes the corresponding Koin scope so no
 * repository can outlive its profile database.
 */
class ProfileSession(val profileId: ProfileId, val database: LocalDatabase)
