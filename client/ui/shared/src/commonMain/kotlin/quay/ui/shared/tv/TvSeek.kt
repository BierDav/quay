package quay.ui.shared.tv

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** One press moves the seeker by a hundredth of the video, but by no less than 5 seconds and no more than a minute. */
private const val STEPS_PER_VIDEO = 100
private const val MIN_STEP_MS = 5_000L
private const val MAX_STEP_MS = 60_000L

/** Presses this close together (a held key) count as one run; every [SPEEDUP_EVERY] of a run the step grows. */
private const val RUN_GAP_MS = 400L
private const val SPEEDUP_EVERY = 5
private const val MAX_SPEEDUP = 4

/** How long the remote rests on the seeker before the video follows the thumb. */
const val TV_SEEK_SETTLE_MS = 800L

/**
 * A seek bar as a TV remote drives it: the D-pad's left and right [step] the thumb along the video, by more the
 * longer a key is held, and the video follows once the remote rests ([commit]): one seek for a whole run of presses,
 * where seeking on every press would stall the video each time.
 */
@Stable
class TvSeek(
    private val positionMs: () -> Long,
    private val durationMs: () -> Long,
    private val seekTo: (Long) -> Unit,
) {
    /** Where the thumb has been moved to and the video hasn't followed yet; null while it shows the playhead. */
    var pendingMs by mutableStateOf<Long?>(null)
        private set

    /** Counts [step]s, so the wait for the remote to rest starts over on every press, even one at either end. */
    var presses by mutableIntStateOf(0)
        private set

    /** How far a single press moves the thumb. */
    val stepMs: Long get() = tvSeekStep(durationMs(), run = 0)

    private var lastStepAt = Long.MIN_VALUE
    private var run = 0

    /** Moves the thumb one step [forward] or back; [now] in milliseconds tells a held key from separate presses. */
    fun step(forward: Boolean, now: Long) {
        val duration = durationMs()
        if (duration <= 0) return
        presses++
        run = if (now - lastStepAt < RUN_GAP_MS) run + 1 else 0
        lastStepAt = now
        val step = tvSeekStep(duration, run)
        val from = pendingMs ?: positionMs()
        pendingMs = (from + if (forward) step else -step).coerceIn(0, duration)
    }

    /** Seeks the video to the thumb, if the remote moved it. */
    fun commit() {
        val target = pendingMs ?: return
        pendingMs = null
        seekTo(target)
    }
}

/** How far one press moves the thumb in a video of [durationMs], the [run]th press of a held key. */
internal fun tvSeekStep(durationMs: Long, run: Int): Long {
    val base = (durationMs / STEPS_PER_VIDEO).coerceIn(MIN_STEP_MS, MAX_STEP_MS)
    return base * (1 + run / SPEEDUP_EVERY).coerceAtMost(MAX_SPEEDUP)
}
