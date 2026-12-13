package quay.data.download

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadGateTest {
    @Test
    fun downloadsRunOneAtATime() = runTest {
        val gate = DownloadGate()
        var running = 0
        var maxRunning = 0
        repeat(5) {
            launch {
                gate.exclusive {
                    running++
                    maxRunning = maxOf(maxRunning, running)
                    delay(100)
                    running--
                }
            }
        }
        advanceUntilIdle()
        assertEquals(1, maxRunning)
    }

    @Test
    fun awaitNoStreamReturnsImmediatelyWithoutStream() = runTest {
        assertFalse(DownloadGate().awaitNoStream())
    }

    @Test
    fun awaitNoStreamWaitsUntilEveryHoldIsReleased() = runTest {
        val gate = DownloadGate()
        val first = gate.holdForStream()
        val second = gate.holdForStream()
        val waiter = async { gate.awaitNoStream() }

        runCurrent()
        assertFalse(waiter.isCompleted)

        first.release()
        runCurrent()
        assertFalse(waiter.isCompleted)

        second.release()
        runCurrent()
        assertTrue(waiter.await())
        assertEquals(0, gate.activeStreams.value)
    }

    @Test
    fun releasingTwiceDoesNotFreeAnotherStream() = runTest {
        val gate = DownloadGate()
        val first = gate.holdForStream()
        gate.holdForStream()

        first.release()
        first.release()

        assertEquals(1, gate.activeStreams.value)
    }
}
