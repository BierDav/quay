package quay.data.profiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * Lends profiles that are signed in here but not open, each to one request and one at a time. What the request opens
 * for the profile closes with it. Opening or signing out that profile goes first and ends the loan ([end]), as its
 * database must never be open twice.
 */
class ProfileLoans {
    private class Loan(val profile: SavedProfile, val work: Job)

    private val one = Mutex()

    @Volatile
    private var loan: Loan? = null

    /** The profile lent now, if any. */
    val lent: SavedProfile? get() = loan?.profile

    /**
     * Runs [block] while [profile] is lent, after any loan before it; null if [end] stopped it. [block] checks first
     * that the profile isn't open: from then on, whoever opens it calls [end] before.
     */
    suspend fun <T : Any> lend(profile: SavedProfile, block: suspend () -> T?): T? = one.withLock {
        try {
            // Returns, or throws, only once what the block opened has closed.
            coroutineScope {
                val work = async(start = CoroutineStart.LAZY) { block() }
                loan = Loan(profile, work)
                work.await()
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            loan = null
        }
    }

    /** Ends the loan of [profileId], if it is lent, and returns once all of it has closed. */
    suspend fun end(profileId: String) {
        loan?.takeIf { it.profile.profileId == profileId }?.work?.cancelAndJoin()
    }
}
