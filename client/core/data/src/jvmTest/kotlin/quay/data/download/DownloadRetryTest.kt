package quay.data.download

import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DownloadRetryTest {
    private val transient: (Throwable) -> Boolean = {
        it is IOException ||
            (it as? DownloadHttpException)?.transient == true
    }

    @Test
    fun aDroppedConnectionIsTriedAgainAfterBackingOff() = runTest {
        var tries = 0
        val result = retryTransient(transient) {
            if (++tries < 3) throw IOException("connection reset")
            "done"
        }
        assertEquals("done", result)
        assertEquals(3, tries)
        assertEquals(2_000L + 4_000L, currentTime)
    }

    @Test
    fun aFailureThatWillNotPassIsThrownAtOnce() = runTest {
        var tries = 0
        val failure = assertFailsWith<DownloadHttpException> {
            retryTransient(transient) {
                tries++
                throw DownloadHttpException(404)
            }
        }
        assertEquals(404, failure.status)
        assertEquals(1, tries)
        assertEquals(0L, currentTime)
    }

    @Test
    fun theLastFailureIsThrownOnceEveryWaitIsUsed() = runTest {
        var tries = 0
        assertFailsWith<DownloadHttpException> {
            retryTransient(transient) {
                tries++
                throw DownloadHttpException(503)
            }
        }
        assertEquals(DOWNLOAD_RETRY_DELAYS_MS.size + 1, tries)
        assertEquals(DOWNLOAD_RETRY_DELAYS_MS.sum(), currentTime)
    }
}
