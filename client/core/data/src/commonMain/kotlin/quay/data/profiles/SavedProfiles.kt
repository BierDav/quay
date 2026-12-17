package quay.data.profiles

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One profile signed in on this device: its server, who it is, and the session token its own sign-in gave it. */
@Serializable
data class SavedProfile(val server: String, val profileId: String, val name: String, val token: String) {
    /** Whether this is [other]'s profile: the same profile on the same server, whatever its session. */
    fun sameAs(other: SavedProfile): Boolean = server == other.server && profileId == other.profileId
}

/**
 * The profiles signed in on this device, in the order they were added, and the one in use last. Each comes from its
 * own sign-in and keeps its own token, so one profile never reaches another's data: switching opens the other
 * profile's session, never this one's under another name.
 */
@Serializable
data class SavedProfiles(val profiles: List<SavedProfile> = emptyList(), val last: String? = null) {
    /** [profile] signed in (again): kept, in place of an older session of the same profile, and the one in use. */
    fun signedIn(profile: SavedProfile): SavedProfiles {
        val index = profiles.indexOfFirst { it.sameAs(profile) }
        val kept = if (index < 0) profiles + profile else profiles.toMutableList().also { it[index] = profile }
        return SavedProfiles(kept, profile.profileId)
    }

    /** [profile] signed out: its session is forgotten, and no profile is in use until one is picked. */
    fun signedOut(profile: SavedProfile): SavedProfiles =
        SavedProfiles(profiles.filterNot { it.sameAs(profile) }, last.takeUnless { it == profile.profileId })

    /** [profile] in use from now on. */
    fun using(profile: SavedProfile): SavedProfiles = copy(last = profile.profileId)

    /** The kept profile [profileId] on [server], or null. */
    fun find(server: String, profileId: String): SavedProfile? =
        profiles.firstOrNull { it.server == server && it.profileId == profileId }

    /**
     * What the app opens on its own as it starts: the only profile signed in. With several, whoever starts the app
     * is asked which one is theirs; with none, to sign in.
     */
    fun atStartup(): SavedProfile? = profiles.singleOrNull()

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** What [encode] wrote; nothing kept, or something unreadable, is no profiles. */
        fun decode(text: String?): SavedProfiles = text?.let {
            runCatching { json.decodeFromString(serializer(), it) }.getOrNull()
        } ?: SavedProfiles()
    }
}
