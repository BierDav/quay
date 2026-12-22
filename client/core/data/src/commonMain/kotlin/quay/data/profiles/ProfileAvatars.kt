package quay.data.profiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import quay.api.QuayApiClient
import quay.api.generated.models.ProfileDTO

/** The photo to keep for this profile. */
fun ProfileDTO.savedAvatar(): SavedAvatar =
    avatarUrl?.takeIf { it.startsWith("https://") }?.let { SavedAvatar(it, avatarBlurHash) } ?: SavedAvatar()

/**
 * Asks for the photo of each of [profiles], through [ask] with that profile's own session, and hands what changed to
 * [keep]. A server that can't be reached or refuses leaves the photo kept before.
 */
suspend fun refreshAvatars(
    profiles: List<SavedProfile>,
    ask: suspend (SavedProfile, suspend (QuayApiClient) -> SavedAvatar?) -> SavedAvatar?,
    keep: suspend (SavedProfile, SavedAvatar) -> Unit,
) = coroutineScope {
    for (profile in profiles) {
        launch {
            try {
                val avatar = ask(profile) { client ->
                    val response = client.auth.getMe()
                    if (response.success) response.body().savedAvatar() else null
                }
                if (avatar != null && avatar != profile.avatar) keep(profile, avatar)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") _: Exception,
            ) {
                // Offline, or nowhere to keep it: the picker shows what it has, and the next time asks again.
            }
        }
    }
}
