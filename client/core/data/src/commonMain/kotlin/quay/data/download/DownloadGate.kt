package quay.data.download

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Keeps offline downloads from competing with streaming for the same connection.
 *
 * Downloads run one at a time, in the order [nextDownload] picks: shows take turns, each with its next episode.
 * Between segments they call [awaitNoStream], which suspends while any player holds a [StreamHold]. A single
 * 1080p download already uses most of a typical home uplink; several at once, or one next to a stream, starve the
 * player.
 */
class DownloadGate {
    private val queue = MutableStateFlow(DownloadQueue())
    private val streams = MutableStateFlow(0)

    /** Number of players currently streaming from the server. */
    val activeStreams: StateFlow<Int> = streams.asStateFlow()

    /** Runs [block] in its turn, once the downloads [nextDownload] puts before it have run. */
    suspend fun <T> exclusive(order: DownloadOrder, block: suspend () -> T): T = inTurn(join(order), block)

    /** Queues a download at once, so downloads queued together run in their order whichever starts first. */
    internal fun join(order: DownloadOrder): DownloadTicket {
        lateinit var ticket: DownloadTicket
        queue.update { current ->
            ticket = DownloadTicket(order, current.queued)
            current.copy(waiting = current.waiting + ticket, queued = current.queued + 1).pick()
        }
        return ticket
    }

    /** Runs [block] once it is [ticket]'s turn, then hands the turn on. */
    internal suspend fun <T> inTurn(ticket: DownloadTicket, block: suspend () -> T): T = try {
        queue.first { it.current === ticket }
        block()
    } finally {
        leave(ticket)
    }

    /** Takes [ticket] out of the queue, handing the turn on if it had it; nothing if it already left. */
    internal fun leave(ticket: DownloadTicket) = queue.update { current ->
        when {
            current.current === ticket -> current.copy(current = null).pick()
            ticket in current.waiting -> current.copy(waiting = current.waiting - ticket)
            else -> current
        }
    }

    /**
     * Suspends while a stream is playing. Returns true if it had to wait, so callers can
     * refresh anything that may have expired in the meantime (such as a playback URL).
     */
    suspend fun awaitNoStream(): Boolean {
        if (streams.value == 0) return false
        streams.first { it == 0 }
        return true
    }

    /** Holds downloads back until [StreamHold.release]; release is idempotent. */
    fun holdForStream(): StreamHold {
        streams.update { it + 1 }
        return StreamHold { streams.update { (it - 1).coerceAtLeast(0) } }
    }
}

/** A running stream that keeps downloads paused; see [DownloadGate.holdForStream]. */
class StreamHold internal constructor(private val onRelease: () -> Unit) {
    private val released = MutableStateFlow(false)

    fun release() {
        if (released.compareAndSet(expect = false, update = true)) onRelease()
    }
}

private data class DownloadQueue(
    val waiting: List<DownloadTicket> = emptyList(),
    val current: DownloadTicket? = null,
    /** When each show last started a download, counted in [starts]. */
    val lastStarted: Map<String, Long> = emptyMap(),
    val starts: Long = 0L,
    val queued: Long = 0L,
) {
    /** Gives the turn to the next download if none has it. */
    fun pick(): DownloadQueue {
        if (current != null) return this
        val next = nextDownload(waiting, lastStarted) ?: return this
        return copy(
            waiting = waiting - next,
            current = next,
            lastStarted = lastStarted + (next.order.show to starts),
            starts = starts + 1,
        )
    }
}
