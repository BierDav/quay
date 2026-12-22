package quay.player

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** What a player shows at one moment, as [PlaybackMeter] needs it. */
data class PlaybackReading(
    val phase: PlaybackPhase,
    /** [PlaybackStatus.playWhenReady]. */
    val wanted: Boolean,
    /** Whether the video itself shows, rather than its cover; a player that plays no picture counts as showing. */
    val shown: Boolean,
    /** Whether it plays at the end of what exists of a video still being made. */
    val atLiveEdge: Boolean = false,
)

/** Why playback waited. */
enum class StallCause {
    /** The stream didn't keep up. */
    REBUFFER,

    /** The user jumped to where nothing was loaded yet. */
    SEEK,

    /** Another audio or subtitle track, or the picture coming back after sound alone. */
    TRACK,

    /** All that exists so far of a video still being made had played. */
    LIVE_EDGE,
}

/** How a wait ended. */
enum class WaitOutcome {
    /** The video played (or stood ready, paused). */
    PLAYED,

    /** The user paused while it waited. */
    PAUSED,

    /** The user closed the player or moved on, still waiting. */
    LEFT,
}

/** One wait of a viewing. */
sealed interface PlaybackWait {
    val duration: Duration
    val outcome: WaitOutcome

    /** How often the stream failed meanwhile, however many tries it then took to come back. */
    val failures: Int

    /** From opening the player to the first picture; [link] of it went into getting the stream's link. */
    data class Startup(
        override val duration: Duration,
        override val outcome: WaitOutcome,
        override val failures: Int,
        val link: Duration?,
    ) : PlaybackWait

    /** Playback stood still at [positionMs] after it had started. */
    data class Stall(
        override val duration: Duration,
        override val outcome: WaitOutcome,
        override val failures: Int,
        val cause: StallCause,
        val positionMs: Long,
    ) : PlaybackWait
}

/**
 * Times every wait of one viewing, from what the player shows ([update]): how long the stream took to start, and each
 * stall after. Every platform's player feeds the same meter, so their numbers compare. Not thread-safe: call it from
 * the player's thread.
 *
 * @param startedAt when the user asked for the video.
 */
class PlaybackMeter(
    private val clock: TimeSource = TimeSource.Monotonic,
    private val startedAt: TimeMark = clock.markNow(),
    private val positionMs: () -> Long,
    private val report: (PlaybackWait) -> Unit,
) {
    private class Stall(val since: TimeMark, val cause: StallCause, val positionMs: Long)

    private var started = false
    private var closed = false
    private var link: Duration? = null
    private var stall: Stall? = null
    private var failures = 0
    private var phase = PlaybackPhase.LOADING

    /** What the user just did that makes the player load, and when. */
    private var asked: Pair<StallCause, TimeMark>? = null

    /** The stream's link arrived; the player opens it from here. */
    fun linked() {
        if (!started && link == null) link = startedAt.elapsedNow()
    }

    /** The user seeks or picks a track: a wait that follows is theirs, not the stream's. */
    fun asked(cause: StallCause) {
        asked = cause to clock.markNow()
    }

    fun update(reading: PlaybackReading) {
        if (closed) return
        if (reading.phase == PlaybackPhase.FAILED && phase != PlaybackPhase.FAILED) failures++
        phase = reading.phase
        val waiting = reading.phase == PlaybackPhase.LOADING || reading.phase == PlaybackPhase.FAILED
        when {
            !started -> if (!waiting && reading.shown) finishStartup(WaitOutcome.PLAYED)
            !waiting -> finishStall(WaitOutcome.PLAYED)
            !reading.wanted -> finishStall(WaitOutcome.PAUSED)
            stall == null -> stall = Stall(clock.markNow(), causeNow(reading), positionMs())
        }
    }

    /** The player closes, or moves on to another video. */
    fun close() {
        if (closed) return
        if (started) finishStall(WaitOutcome.LEFT) else finishStartup(WaitOutcome.LEFT)
        closed = true
    }

    private fun causeNow(reading: PlaybackReading): StallCause {
        val recent = asked?.takeIf { (_, at) -> at.elapsedNow() < ASKED_FOR }?.first
        asked = null
        return recent ?: if (reading.atLiveEdge) StallCause.LIVE_EDGE else StallCause.REBUFFER
    }

    private fun finishStartup(outcome: WaitOutcome) {
        started = true
        // A seek or track picked while it opened has had its wait.
        asked = null
        report(PlaybackWait.Startup(startedAt.elapsedNow(), outcome, failures, link))
        failures = 0
    }

    private fun finishStall(outcome: WaitOutcome) {
        val ended = stall ?: return
        stall = null
        val duration = ended.since.elapsedNow()
        if (duration >= SHORTEST) {
            report(PlaybackWait.Stall(duration, outcome, failures, ended.cause, ended.positionMs))
        }
        failures = 0
    }

    private companion object {
        /** Players report buffering for a frame or two as they resume; nobody sees that. */
        val SHORTEST = 250.milliseconds

        /** How soon after a seek the player starts waiting because of it. */
        val ASKED_FOR = 2.seconds
    }
}
