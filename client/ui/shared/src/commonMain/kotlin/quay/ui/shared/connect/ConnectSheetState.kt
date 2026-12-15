package quay.ui.shared.connect

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign

/**
 * How far the phone's Connect controller is open: 0 is the mini player, 1 the full sheet it grows into.
 *
 * A drag moves it with the finger, one to one, and past either end with a rubber band ([bounce]). Let go, it
 * settles open or closed with [spec] (the theme's spatial spring, which the overlay sets) carrying the fling's
 * velocity: a fling past [flingAt] goes its way, otherwise it settles at the nearer end. The position is plain
 * state, so drags set it at once; only the settling runs frame by frame, in [run].
 */
@Stable
class ConnectSheetState {
    /** How far open, unclamped: a spring may overshoot either end a little. */
    private var raw by mutableFloatStateOf(0f)
    private var extent = 1f

    /** How far open, 0 to 1. */
    val progress: Float get() = raw.coerceIn(0f, 1f)

    /** Where it is heading: 1 while open or opening. */
    var target by mutableFloatStateOf(0f)
        private set

    /** Whether it is settling; [run] steps it every frame meanwhile. */
    var springing by mutableStateOf(false)
        private set

    /** Whether a drag is moving the sheet now; the controller's scrolling hands it the rest of the gesture. */
    var dragging = false
        private set

    /** The spring it settles with. */
    var spec: AnimationSpec<Float> = spring()

    /** Thresholds in pixels and pixels per second; the overlay sets them from dp. */
    var flingAt = 500f
    var bounceLimit = 64f

    /** The click when a drag carries it to the other end. */
    var click: () -> Unit = {}

    private var from = 0f
    private var generation = 0
    private val requests = Channel<Settle>(Channel.CONFLATED)

    /** Past either end, softly capped: negative past open (content rides up), positive past closed. */
    val bounce: Float
        get() {
            val over = when {
                raw > 1f -> -(raw - 1f) * extent
                raw < 0f -> -raw * extent
                else -> 0f
            }
            return sign(over) * bounceLimit * (1f - exp(-abs(over) / bounceLimit))
        }

    fun expand() = settle(1f, 0f)

    fun collapse() = settle(0f, 0f)

    /** Jumps to [progress] without motion, e.g. for screenshots and tests. */
    fun snapTo(progress: Float) {
        generation++
        springing = false
        dragging = false
        raw = progress.coerceIn(0f, 1f)
        target = if (progress >= 0.5f) 1f else 0f
    }

    private fun settle(end: Float, velocity: Float) {
        target = end
        generation++
        springing = true
        requests.trySend(Settle(end, velocity, generation))
    }

    /**
     * A drag by [delta] pixels (down positive) over a travel of [extent] pixels. Past either end it meets a rubber
     * band, unless [overshoot] is false: then it stops at the end and returns only the part it used, leaving the
     * rest to the sheet's own scrolling.
     */
    fun drag(delta: Float, extent: Float, overshoot: Boolean = true): Float {
        if (extent > 0f) this.extent = extent
        if (!dragging) {
            dragging = true
            generation++
            springing = false
            from = target
        }
        val step = -delta / this.extent
        val next = raw + step
        val moved = when {
            !overshoot -> next.coerceIn(minOf(raw, 0f), maxOf(raw, 1f))
            next in 0f..1f -> next
            else -> raw + step * RUBBER
        }
        val used = -(moved - raw) * this.extent
        raw = moved
        target = if (raw >= 0.5f) 1f else 0f
        return used
    }

    /** The finger left at [velocity] pixels a second (down positive). */
    fun release(velocity: Float, extent: Float) {
        if (extent > 0f) this.extent = extent
        val dragged = dragging
        dragging = false
        val end = when {
            abs(velocity) >= flingAt -> if (velocity < 0f) 1f else 0f
            raw >= 0.5f -> 1f
            else -> 0f
        }
        if (dragged && end != from) click()
        settle(end, -velocity / this.extent)
    }

    /** Runs the settling springs for as long as the caller runs it. */
    suspend fun run() {
        for (request in requests) {
            if (request.generation != generation) continue
            try {
                animate(raw, request.end, request.velocity, spec) { value, _ ->
                    if (request.generation != generation) throw Superseded()
                    raw = value
                }
            } catch (_: Superseded) {
                // A drag or a newer request took over.
            }
            if (request.generation == generation) {
                raw = request.end
                springing = false
            }
        }
    }

    private class Settle(val end: Float, val velocity: Float, val generation: Int)

    private class Superseded : Exception()

    private companion object {
        /** How much of a drag past either end moves the sheet. */
        const val RUBBER = 0.35f
    }
}
