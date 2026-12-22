package quay.data.profiles

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A profile's photo at the identity provider and the BlurHash that previews it; both null for one without a photo. */
@Serializable
data class SavedAvatar(val url: String? = null, val blurHash: String? = null)

/**
 * One profile signed in on this device: its server, who it is, and the session token its own sign-in gave it.
 * [avatar] is null until the server was asked for it: profiles kept before photos were, say.
 */
@Serializable
data class SavedProfile(
    val server: String,
    val profileId: String,
    val name: String,
    val token: String,
    val avatar: SavedAvatar? = null,
) {
    /** Whether this is [other]'s profile: the same profile on the same server, whatever its session. */
    fun sameAs(other: SavedProfile): Boolean = server == other.server && profileId == other.profileId
}

/** Which profile is meant, whatever its session: [profileId] on [server]. */
@Serializable
data class ProfileKey(val server: String, val profileId: String)

/**
 * The profiles signed in on this device, in the order they were added, the one in use last, and the one to open at
 * startup without asking ([default]), if any. Each comes from its
 * own sign-in and keeps its own token, so one profile never reaches another's data: switching opens the other
 * profile's session, never this one's under another name.
 */
@Serializable
data class SavedProfiles(
    val profiles: List<SavedProfile> = emptyList(),
    val last: String? = null,
    val default: ProfileKey? = null,
) {
    /** [profile] signed in (again): kept, in place of an older session of the same profile, and the one in use. */
    fun signedIn(profile: SavedProfile): SavedProfiles {
        val index = profiles.indexOfFirst { it.sameAs(profile) }
        val kept = if (index < 0) profiles + profile else profiles.toMutableList().also { it[index] = profile }
        return copy(profiles = kept, last = profile.profileId)
    }

    /** [profile] signed out: its session is forgotten, and no profile is in use until one is picked. */
    fun signedOut(profile: SavedProfile): SavedProfiles = SavedProfiles(
        profiles.filterNot { it.sameAs(profile) },
        last.takeUnless { it == profile.profileId },
        default.takeUnless { isDefault(profile) },
    )

    /** [profile] opened at startup from now on, without asking; null to ask again. */
    fun withDefault(profile: SavedProfile?): SavedProfiles =
        copy(default = profile?.let { ProfileKey(it.server, it.profileId) })

    /** Whether [profile] opens at startup without asking. */
    fun isDefault(profile: SavedProfile): Boolean = default == ProfileKey(profile.server, profile.profileId)

    /** [profile] in use from now on. */
    fun using(profile: SavedProfile): SavedProfiles = copy(last = profile.profileId)

    /** [avatar] is [profile]'s photo now, unless it signed out or in again since its session asked. */
    fun withAvatar(profile: SavedProfile, avatar: SavedAvatar): SavedProfiles = copy(
        profiles = profiles.map {
            if (it.sameAs(profile) && it.token == profile.token) it.copy(avatar = avatar) else it
        },
    )

    /** The kept profile [profileId] on [server], or null. */
    fun find(server: String, profileId: String): SavedProfile? =
        profiles.firstOrNull { it.server == server && it.profileId == profileId }

    /**
     * What the app opens on its own as it starts: the default profile, or the only one signed in. With several and no
     * default, whoever starts the app is asked which one is theirs; with none, to sign in.
     */
    fun atStartup(): SavedProfile? = profiles.firstOrNull(::isDefault) ?: profiles.singleOrNull()

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** What [encode] wrote; nothing kept, or something unreadable, is no profiles. */
        fun decode(text: String?): SavedProfiles = text?.let {
            runCatching { json.decodeFromString(serializer(), it) }.getOrNull()
        } ?: SavedProfiles()
    }
}
