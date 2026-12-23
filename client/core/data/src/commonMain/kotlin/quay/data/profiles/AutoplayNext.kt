package quay.data.profiles

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import quay.data.db.QuayDatabase
import quay.data.model.ProfileId
import kotlin.time.Instant

/**
 * Whether the next episode starts by itself in a show's credits, for one profile on all its devices. The server keeps
 * it ([api]; none while signed out) and sync brings it back into [database].
 */
class AutoplayNext internal constructor(database: QuayDatabase, profileId: ProfileId, private val api: QuayApiClient?) {
    private val row = database.profilesQueries.selectAutoplayNext(profileId.value)

    /** What was chosen on this device, which counts while the synced row is still [at] the revision it was then. */
    private class Choice(val enabled: Boolean, val at: Instant?)

    private val chosen = MutableStateFlow<Choice?>(null)
    private val saving = Mutex()

    /** The setting now: a choice made here counts at once, and on is the default. */
    val enabled: Flow<Boolean> = row.asFlow()
        .mapToOneOrNull(Dispatchers.Default)
        .combine(chosen) { synced, choice ->
            if (choice != null && choice.at == synced?.updated_at) choice.enabled else synced?.autoplay_next != 0L
        }
        .distinctUntilChanged()

    /**
     * Turns it on or off. False when the server did not take it: the choice then holds on this device until the app
     * restarts or the profile changes.
     */
    suspend fun set(enabled: Boolean): Boolean =
        // The player may close right after the choice, which must still be saved; two quick ones are saved in order.
        withContext(NonCancellable) {
            chosen.value = Choice(enabled, row.awaitAsOneOrNull()?.updated_at)
            saving.withLock {
                try {
                    api?.auth?.putProfileSettings(PutProfileSettingsInputBody(enabled))?.success == true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        }
}
