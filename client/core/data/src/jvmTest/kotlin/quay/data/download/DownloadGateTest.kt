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
        repeat(5) { index ->
            launch {
                gate.exclusive(DownloadOrder("film-$index")) {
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
    fun showsTakeTurnsWithTheirNextEpisode() {
        val gate = DownloadGate()
        // Queued out of episode order, one show after the other, as keep next and the title page do.
        val tickets = listOf(
            gate.join(DownloadOrder("a", 1, 1)),
            gate.join(DownloadOrder("a", 1, 3)),
            gate.join(DownloadOrder("a", 1, 2)),
            gate.join(DownloadOrder("b", 1, 2)),
            gate.join(DownloadOrder("b", 1, 1)),
        )
        assertEquals(listOf("a1", "b1", "a2", "b2", "a3"), drain(gate, tickets))
    }

    @Test
    fun aShowQueuedLaterJoinsTheRotation() {
        val gate = DownloadGate()
        val first = listOf(1, 2, 3).map { gate.join(DownloadOrder("a", 1, it)) }
        gate.leave(first[0]) // a1 ran, and a2 runs now
        val film = gate.join(DownloadOrder("film"))
        val laterShow = listOf(2, 1).map { gate.join(DownloadOrder("b", 2, it)) }
        assertEquals(listOf("a2", "film0", "b1", "a3", "b2"), drain(gate, first.drop(1) + film + laterShow))
    }

    @Test
    fun aCancelledDownloadGivesUpItsTurn() {
        val gate = DownloadGate()
        val tickets = listOf(1, 2, 3).map { gate.join(DownloadOrder("a", 1, it)) }
        gate.leave(tickets[1]) // removed while it waited
        gate.leave(tickets[1]) // and again when its job completes: nothing more happens
        assertEquals(listOf("a1", "a3"), drain(gate, tickets - tickets[1]))
    }

    /** Runs every one of [tickets] to the end, naming each by its show and episode in the order they got the turn. */
    private fun drain(gate: DownloadGate, tickets: List<DownloadTicket>): List<String> {
        val ran = mutableListOf<String>()
        runTest {
            for (ticket in tickets) {
                launch { gate.inTurn(ticket) { ran += ticket.order.show + ticket.order.episode } }
            }
            advanceUntilIdle()
        }
        return ran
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
