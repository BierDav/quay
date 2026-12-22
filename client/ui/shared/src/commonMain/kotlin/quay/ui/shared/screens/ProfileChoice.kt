package quay.ui.shared.screens

import quay.data.profiles.SavedProfile

/**
 * A profile signed in on this device, as the picker ([SharedProfilePickerScreen]) shows it: [avatarUrl] is its photo,
 * if it has one, and [avatarBlurHash] what to show while that loads.
 */
data class ProfileChoice(
    val id: String,
    val name: String,
    val server: String,
    val avatarUrl: String? = null,
    val avatarBlurHash: String? = null,
)

/** This profile as the picker shows it. */
fun SavedProfile.toChoice() = ProfileChoice(profileId, name, server, avatar?.url, avatar?.blurHash)
