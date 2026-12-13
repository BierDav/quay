package quay.data.download

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps offline downloads from competing with streaming for the same connection.
 *
 * Downloads run one at a time through [exclusive], and between segments they call
 * [awaitNoStream], which suspends while any player holds a [StreamHold]. A single
 * 1080p download already uses most of a typical home uplink; several at once, or
 * one next to a stream, starve the player.
 */
class DownloadGate {
    private val turn = Mutex()
    private val streams = MutableStateFlow(0)

    /** Number of players currently streaming from the server. */
    val activeStreams: StateFlow<Int> = streams.asStateFlow()

    /** Runs [block] once no other download is running. */
    suspend fun <T> exclusive(block: suspend () -> T): T = turn.withLock { block() }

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
