package quay.ui.shared.connect

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * How far the Connect controller is open: 0 is the mini player, 1 the full sheet it grows into.
 *
 * It moves the way the old Prism inbox did, after Android 16's notification shade: dragged, the sheet first
 * follows half the finger's travel (attached); past [detachAt] it lets go with a click and springs to the
 * finger, and back under [attachAt] it attaches again. Let go attached, it only completes on a fling toward
 * the other end and otherwise springs back with a little bounce; let go detached, it completes unless flung
 * back. A spring that overshoots shows it as [bounce]. The position is plain state: drags set it at once and
 * only springs run frame by frame ([run]), so nothing lags behind the finger.
 */
@Stable
class ConnectSheetState {
    private var shown by mutableFloatStateOf(0f)
    private var base by mutableFloatStateOf(0f)
    private var extent = 1f

    /** How far open, 0 to 1. */
    val progress: Float get() = (base + shown / extent).coerceIn(0f, 1f)

    /** Where it is heading: 1 while open or opening. */
    var target by mutableFloatStateOf(0f)
        private set

    /** Whether a spring is running; [run] steps it every frame meanwhile. */
    var springing by mutableStateOf(false)
        private set

    /** Thresholds in pixels and pixels per second; the overlay sets them from dp. */
    var detachAt = 144f
    var attachAt = 112f
    var flingAt = 500f
    var bounceLimit = 64f

    /** The click at the detach and attach points and when a drag completes. */
    var click: () -> Unit = {}

    /** Whether a drag is moving the sheet now; the controller's scrolling hands it the rest of the gesture. */
    var dragging = false
        private set
    private var travel = 0f
    private var detached = false
    private var side = 0f
    private var lastSample = 0L
    private var fingerVelocity = 0f

    private var goal = 0f
    private var velocity = 0f
    private var stiffness = OPEN_STIFFNESS
    private var damping = OPEN_DAMPING
    private var following = false

    /** Past either end, softly capped: negative past open (content rides up), positive past closed. */
    val bounce: Float
        get() {
            val raw = base * extent + shown
            val over = when {
                raw > extent -> -(raw - extent)
                raw < 0f -> -raw
                else -> 0f
            }
            return sign(over) * bounceLimit * (1f - exp(-abs(over) / bounceLimit))
        }

    fun expand() = settleAt(1f, velocity)

    fun collapse() = settleAt(0f, velocity)

    /** Jumps to [progress] without motion, e.g. for screenshots and tests. */
    fun snapTo(progress: Float) {
        springing = false
        dragging = false
        base = if (progress >= 1f) 1f else 0f
        shown = (progress.coerceIn(0f, 1f) - base) * extent
        target = if (progress >= 0.5f) 1f else 0f
    }

    private fun setExtent(value: Float) {
        if (value > 0f && value != extent) {
            val p = progress
            extent = value
            shown = (p - base) * value
        }
    }

    private fun springTo(to: Float, k: Float, zeta: Float, v: Float, follow: Boolean) {
        goal = to
        velocity = v
        stiffness = k
        damping = zeta
        following = follow
        springing = true
    }

    private fun settleAt(end: Float, v: Float) {
        val p = progress
        base = if (end == 1f) 0f else 1f
        shown = (p - base) * extent
        target = end
        springTo((end - base) * extent, OPEN_STIFFNESS, OPEN_DAMPING, v, follow = false)
    }

    /**
     * A drag by [delta] pixels (down positive) over a travel of [extent] pixels, at [nanos]. Returns the part
     * of [delta] it used; what is left belongs to the sheet's own scrolling.
     */
    fun drag(delta: Float, extent: Float, nanos: Long): Float {
        setExtent(extent)
        if (!dragging) startDrag(nanos)
        var next = travel - delta
        if (base == 1f) next = next.coerceAtMost(0f)
        val used = travel - next
        travel = next
        val dt = (nanos - lastSample) / 1e9f
        if (dt > 0f) fingerVelocity = (-delta / dt) * 0.6f + fingerVelocity * 0.4f
        lastSample = nanos
        when {
            !detached && abs(travel) >= detachAt -> {
                detached = true
                side = sign(travel)
                click()
                springTo(travel, FOLLOW_STIFFNESS, FOLLOW_DAMPING, side * abs(fingerVelocity), follow = true)
            }

            detached && abs(travel) <= attachAt -> {
                detached = false
                click()
                springTo(travel * 0.5f, ATTACH_STIFFNESS, FOLLOW_DAMPING, -side * abs(fingerVelocity), follow = true)
            }

            springing && following -> goal = if (detached) travel else travel * 0.5f

            else -> {
                springing = false
                shown = if (detached) travel else travel * 0.5f
            }
        }
        target = progress
        return used
    }

    private fun startDrag(nanos: Long) {
        dragging = true
        val p = progress
        val caught = springing && p > 0f && p < 1f
        base = when {
            caught -> if (target >= 0.5f) 1f else 0f
            p >= 0.5f -> 1f
            else -> 0f
        }
        shown = (p - base) * extent
        if (base == 1f) shown = shown.coerceAtMost(0f)
        travel = shown * 2f
        detached = abs(travel) >= detachAt
        if (detached) {
            travel = shown
            side = sign(travel)
        }
        springing = false
        fingerVelocity = 0f
        lastSample = nanos
    }

    /** The finger left at [velocity] pixels a second (down positive). */
    fun release(velocity: Float, extent: Float) {
        setExtent(extent)
        val toward = -velocity
        if (!dragging) {
            settleAt(if (progress >= 0.5f) 1f else 0f, toward)
            return
        }
        dragging = false
        if (base == 1f && shown == 0f && !springing) {
            detached = false
            target = 1f
            return
        }
        val other = 1f - base
        val toOther = sign(other - base)
        val flung = abs(toward) >= flingAt
        val complete = if (!detached || side != toOther) {
            flung && sign(toward) == toOther
        } else {
            !(flung && sign(toward) != side)
        }
        if (complete && !detached) click()
        detached = false
        if (complete) {
            settleAt(other, toward)
        } else {
            target = base
            springTo(0f, RETURN_STIFFNESS, RETURN_DAMPING, toward, follow = false)
        }
    }

    /** One frame of the running spring, [dt] seconds after the last. */
    fun frame(dt: Float) {
        if (!springing) return
        var left = dt.coerceAtMost(MAX_FRAME)
        val c = 2f * damping * sqrt(stiffness)
        while (left > 0f) {
            val h = left.coerceAtMost(STEP)
            velocity += (-stiffness * (shown - goal) - c * velocity) * h
            shown += velocity * h
            left -= h
        }
        if (abs(shown - goal) < 0.5f && abs(velocity) < 20f) {
            shown = goal
            velocity = 0f
            springing = false
            if (!dragging && (progress <= 0f || progress >= 1f)) {
                base = if (progress >= 1f) 1f else 0f
                shown = 0f
            }
        }
    }

    /** Steps the springs every frame while one runs, for as long as the caller runs it. */
    suspend fun run() {
        snapshotFlow { springing }.collect { running ->
            if (!running) return@collect
            var last = 0L
            while (springing) {
                withFrameNanos { now ->
                    if (last != 0L) frame((now - last) / 1e9f)
                    last = now
                }
            }
        }
    }

    private companion object {
        const val OPEN_STIFFNESS = 380f
        const val OPEN_DAMPING = 0.86f
        const val FOLLOW_STIFFNESS = 800f
        const val ATTACH_STIFFNESS = 850f
        const val FOLLOW_DAMPING = 0.95f
        const val RETURN_STIFFNESS = 550f
        const val RETURN_DAMPING = 0.52f
        const val STEP = 0.004f
        const val MAX_FRAME = 0.05f
    }
}
