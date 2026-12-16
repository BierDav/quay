package quay.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Waits between tries of one download step: a dropped connection or a busy server often passes within a minute. */
val DOWNLOAD_RETRY_DELAYS_MS = listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L)

/** A server answer other than 2xx while downloading. */
class DownloadHttpException(val status: Int) : Exception("HTTP $status") {
    /** Rate limits and server errors may pass; anything else (an expired or unknown video) will not. */
    val transient: Boolean get() = status == 429 || status >= 500
}

/**
 * Runs [block], and after a failure that [transient] accepts runs it again after each of [delaysMs]. The last
 * failure, or the first one that is not transient, is thrown.
 */
@Suppress("TooGenericExceptionCaught") // [transient] decides which failures are worth another try.
suspend fun <T> retryTransient(
    transient: (Throwable) -> Boolean,
    delaysMs: List<Long> = DOWNLOAD_RETRY_DELAYS_MS,
    block: suspend () -> T,
): T {
    for (wait in delaysMs) {
        try {
            return block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!transient(failure)) throw failure
        }
        delay(wait)
    }
    return block()
}
