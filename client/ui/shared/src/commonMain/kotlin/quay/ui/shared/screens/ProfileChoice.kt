package quay.ui.shared.screens

import androidx.compose.runtime.Immutable
import quay.data.profiles.SavedProfiles

/**
 * A profile signed in on this device, as the picker ([SharedProfilePickerScreen]) shows it: [avatarUrl] is its photo,
 * if it has one, and [avatarBlurHash] what to show while that loads. The [default] one opens at startup without asking.
 */
data class ProfileChoice(
    val id: String,
    val name: String,
    val server: String,
    val avatarUrl: String? = null,
    val avatarBlurHash: String? = null,
    val default: Boolean = false,
)

/** These profiles as the picker shows them. */
fun SavedProfiles.toChoices(): List<ProfileChoice> = profiles.map {
    ProfileChoice(it.profileId, it.name, it.server, it.avatar?.url, it.avatar?.blurHash, isDefault(it))
}

/** What can be done with the profiles signed in on this device. Each app's sign-in does it. */
interface ProfileActions {
    /** Opens [profile] with its own session, closing the one open. */
    fun pick(profile: ProfileChoice)

    /** Signs in another profile, beside those here. */
    fun add()

    /** Opens [profile] at startup from now on, without asking who is watching; null asks again. */
    fun setDefault(profile: ProfileChoice?)

    /** Signs [profile] out of this device, whether it is the one open or not. The others stay. */
    fun signOut(profile: ProfileChoice)
}

/** The profiles signed in on this device ([choices]), and what can be done with them. */
@Immutable
data class DeviceProfiles(val choices: List<ProfileChoice>, val actions: ProfileActions)
