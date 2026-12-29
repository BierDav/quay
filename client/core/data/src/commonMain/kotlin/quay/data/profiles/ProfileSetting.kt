package quay.data.profiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import quay.api.QuayApiClient
import quay.api.generated.models.PutProfileSettingsInputBody
import quay.data.db.LocalDatabase
import quay.data.db.ProfileEntity
import quay.data.model.ProfileId
import kotlin.time.Instant

/**
 * One of a profile's settings, on or off on all its devices. The server keeps it ([api]; none while signed out) and
 * sync brings it back into [database]: [read] takes it from the synced row, null while there is none, and [change]
 * puts it into what the server is asked to change.
 */
class ProfileSetting private constructor(
    private val database: LocalDatabase,
    private val profileId: ProfileId,
    private val api: QuayApiClient?,
    private val read: (ProfileEntity?) -> Boolean,
    private val change: (Boolean) -> PutProfileSettingsInputBody,
    /** Whether turning it off here holds until a synced row says so too, whatever else of the profile changes. */
    private val offHolds: Boolean = false,
) {
    /**
     * What was chosen on this device, which counts while the synced row is still [at] the revision it was then. With
     * [offHolds] turning it off counts until the row is at the revision that [took] it.
     */
    private class Choice(val enabled: Boolean, val at: Instant?, val took: Instant? = null)

    private val chosen = MutableStateFlow<Choice?>(null)
    private val saving = Mutex()

    /** The setting now: a choice made here counts at once. */
    val enabled: Flow<Boolean> = database.watch { profiles().watch(profileId) }
        .combine(chosen) { synced, choice ->
            when {
                choice == null -> read(synced)

                choice.at == synced?.updatedAt -> choice.enabled

                offHolds && !choice.enabled -> {
                    val at = synced?.updatedAt
                    // An older row that is still to be read says off for an earlier choice.
                    val newer = at != null && (choice.at == null || at > choice.at)
                    if (choice.took == null && newer && !read(synced)) {
                        chosen.compareAndSet(choice, Choice(false, choice.at, took = at))
                    }
                    // From then on a later choice from another device counts again.
                    choice.took != null && at != null && at >= choice.took && read(synced)
                }

                else -> read(synced)
            }
        }
        .distinctUntilChanged()

    /**
     * Turns it on or off. False when the server did not take it: the choice then holds on this device until the app
     * restarts or the profile changes.
     */
    suspend fun set(enabled: Boolean): Boolean =
        // The player may close right after the choice, which must still be saved; two quick ones are saved in order.
        withContext(NonCancellable) {
            chosen.value = Choice(enabled, database.read { profiles().get(profileId) }?.updatedAt)
            saving.withLock {
                try {
                    api?.auth?.putProfileSettings(change(enabled))?.success == true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        }

    internal companion object {
        /** Whether the next episode starts by itself in a show's credits; it does by default. */
        fun autoplayNext(database: LocalDatabase, profileId: ProfileId, api: QuayApiClient?) = ProfileSetting(
            database,
            profileId,
            api,
            read = { it?.autoplayNext != false },
            change = { PutProfileSettingsInputBody(autoplayNext = it) },
        )

        /** Whether the player shows the tools that create skips and contribute them to SkipDB; not by default. */
        fun skipTools(database: LocalDatabase, profileId: ProfileId, api: QuayApiClient?) = ProfileSetting(
            database,
            profileId,
            api,
            read = { it?.skipTools == true },
            change = { PutProfileSettingsInputBody(skipTools = it) },
        )

        /**
         * Whether the apps report how this profile uses Quay, where the server collects that. On until turned off, but
         * only once the row is there to say so.
         */
        fun shareUsage(database: LocalDatabase, profileId: ProfileId, api: QuayApiClient?) = ProfileSetting(
            database,
            profileId,
            api,
            read = { it?.shareUsage == true },
            change = { PutProfileSettingsInputBody(shareUsage = it) },
            offHolds = true,
        )
    }
}
