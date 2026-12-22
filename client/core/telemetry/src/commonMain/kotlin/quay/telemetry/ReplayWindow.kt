package quay.telemetry

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What an interaction means for the replay. */
enum class ReplayStep {
    /** It records already. */
    CONTINUE,

    /** It carries on after a pause. */
    RESUME,

    /** A replay of its own starts: the one before is long over, or as long as one may be. */
    START,
}

/**
 * When a session replay records: while the user interacts with the app and [tail] after, so what the interaction led
 * to is seen too. The rest is left out, such as the film someone watches. Times are milliseconds of any one clock.
 */
class ReplayWindow(
    private val tail: Duration = 5.seconds,
    private val apart: Duration = 5.minutes,
    /** Sentry ends a replay at an hour. */
    private val longest: Duration = 55.minutes,
) {
    private var startedMs: Long? = null
    private var lastMs = 0L
    private var recording = false

    /** The user did something at [nowMs]. */
    fun interaction(nowMs: Long): ReplayStep {
        val started = startedMs
        val over = started == null || nowMs - lastMs >= apart.inWholeMilliseconds ||
            nowMs - started >= longest.inWholeMilliseconds
        val step = when {
            over -> ReplayStep.START
            recording -> ReplayStep.CONTINUE
            else -> ReplayStep.RESUME
        }
        if (over) startedMs = nowMs
        lastMs = nowMs
        recording = true
        return step
    }

    /** How long after [nowMs] the replay pauses if nothing happens; null once it has, which this call decides. */
    fun remainingMs(nowMs: Long): Long? {
        if (!recording) return null
        val left = lastMs + tail.inWholeMilliseconds - nowMs
        if (left > 0) return left
        recording = false
        return null
    }
}
