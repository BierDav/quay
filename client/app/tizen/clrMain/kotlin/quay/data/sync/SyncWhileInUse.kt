package quay.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import quay.data.di.ActiveProfileHost
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** As in Android's QuayApplication. */
private val SYNC_PAUSE_AFTER = 60.seconds

/**
 * Keeps the profile's sync stream open only while [inUse], and for [pauseAfter] after, so what was just written uploads. As
 * `syncWhileInUse` in Android's QuayApplication does on a phone; an Android TV never pauses, because it stays a target for Quay
 * Connect, which this app doesn't have. The app catches up once it is used again; writes made meanwhile stay queued until then.
 * Runs until it is cancelled.
 */
suspend fun ActiveProfileHost.syncWhileInUse(
    inUse: StateFlow<Boolean>,
    pauseAfter: Duration = SYNC_PAUSE_AFTER,
    failed: (Exception) -> Unit,
) {
    var first = true
    inUse.collectLatest { used ->
        // Started out of sight, it doesn't connect at all.
        if (!used && !first) delay(pauseAfter)
        first = false
        try {
            setSyncPaused(!used)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception, // Whatever stops one switch, the next one is tried all the same.
        ) {
            // The profile closed meanwhile; the next one connects as this says.
            failed(e)
        }
    }
}
