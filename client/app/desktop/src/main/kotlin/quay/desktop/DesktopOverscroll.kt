package quay.desktop

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationEndReason
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.OverscrollFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.withSign

@Composable
internal fun DesktopOverscroll(content: @Composable (Modifier, TrackpadBackLink) -> Unit) {
    val scope = rememberCoroutineScope()
    val pan = remember(scope) { TrackpadPan() }
    val factory = remember(scope, pan) { TrackpadStretchFactory(scope, pan) }
    CompositionLocalProvider(LocalOverscrollFactory provides factory) {
        content(Modifier.trackpadEdges(pan), pan)
    }
}

private class TrackpadPan : TrackpadBackLink {
    override var onSidewaysPull: () -> Boolean = { false }
    var active = false
    val stretched = mutableSetOf<StretchMotion>()

    /** Every scroll container's stretch, for pulls past an edge the container itself never hears of. */
    val stretches = mutableSetOf<TrackpadStretch>()
    var root: LayoutCoordinates? = null

    /** The scroll container that takes this pan. */
    var scrolling: TrackpadStretch? = null
    private val fingers = VelocityTracker()
    private var travel = Offset.Zero

    /** Fingers resting on the trackpad, until they lift; null while none do. */
    private var touching: CompletableJob? = null
    private val flings = mutableSetOf<Fling>()

    /** Containers whose fling the fingers stopped, as long as this pan hasn't scrolled them itself. */
    val held = mutableSetOf<TrackpadStretch>()

    private class Fling(val container: TrackpadStretch, val job: Job) {
        /** The touch that stopped it, if one did. */
        var stoppedBy: Job? = null
    }

    override fun touch() {
        val touch = touching ?: Job().also { touching = it }
        flings.forEach {
            it.stoppedBy = touch
            held += it.container
            it.job.cancel()
        }
    }

    override fun lift() {
        touching?.complete()
        touching = null
    }

    /** Runs [fling] and returns what it left, or null once fingers that came down on it have lifted again. */
    suspend fun flingUntilTouched(container: TrackpadStretch, fling: suspend () -> Velocity): Velocity? =
        coroutineScope {
            val job = async(start = CoroutineStart.UNDISPATCHED) { fling() }
            val running = Fling(container, job)
            flings += running
            try {
                job.await()
            } catch (interrupted: CancellationException) {
                // Without fingers down, another scroll took over.
                val touch = running.stoppedBy ?: throw interrupted
                ensureActive()
                touch.join()
                null
            } finally {
                flings -= running
            }
        }

    override fun endPan() = letGo(Offset.Zero)

    /** The fingers lifted: what they stretched carries on at their speed before it springs back. */
    fun release(timeMillis: Long) {
        // Fingers that rested before lifting have no speed left; the tracker only sees that with a last position.
        fingers.addPosition(timeMillis, travel)
        val velocity = fingers.calculateVelocity()
        letGo(Offset(velocity.x, velocity.y))
    }

    private fun letGo(velocity: Offset) {
        active = false
        scrolling = null
        fingers.resetTracking()
        travel = Offset.Zero
        stretched.forEach { it.release(velocity) }
        stretched.clear()
    }

    fun track(timeMillis: Long, delta: Offset) {
        travel += delta
        fingers.addPosition(timeMillis, travel)
    }

    /** A pull the scrolling container took but dropped, as Compose does for the rest of a pan that reached an edge. */
    fun pullOn(delta: Offset) {
        val container = scrolling ?: return
        if (container.stuckToward(delta) && !pullsBack(delta)) container.pull(container.alongAxis(delta))
    }

    /** Whether [leftover], a sideways scroll nothing took, goes to the back swipe instead of a stretch. */
    fun pullsBack(leftover: Offset): Boolean = abs(leftover.x) > abs(leftover.y) && onSidewaysPull()

    /**
     * A pull at [position] that no scroll container took: the innermost one under it that scrolls along the pull
     * stretches, or, when none is known to, the outermost one, so a row never stretches across its own axis.
     */
    fun pullAt(position: Offset, delta: Offset) {
        if (pullsBack(delta)) return
        val point = root?.takeIf { it.isAttached }?.localToWindow(position) ?: return
        val sideways = abs(delta.x) > abs(delta.y)
        val under = stretches.filter { it.bounds.contains(point) }
        val target = under.filter { it.sideways == sideways }.minByOrNull { it.bounds.width * it.bounds.height }
            ?: under.filter { it.sideways == null }.maxByOrNull { it.bounds.width * it.bounds.height }
        target?.pull(if (sideways) Offset(delta.x, 0f) else Offset(0f, delta.y))
    }
}

private fun Modifier.trackpadEdges(pan: TrackpadPan): Modifier = onGloballyPositioned {
    pan.root = it
}.pointerInput(pan) {
    try {
        awaitPointerEventScope {
            while (true) {
                val type = awaitPointerEvent(PointerEventPass.Initial).type
                if (type == PointerEventType.PanStart || type == PointerEventType.PanMove) pan.active = true
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull() ?: continue
                when (type) {
                    PointerEventType.PanEnd -> pan.release(change.uptimeMillis)

                    PointerEventType.PanMove -> {
                        val delta = -change.panOffset
                        pan.track(change.uptimeMillis, delta)
                        // Desktop scrollables skip events directed beyond an already reached edge.
                        if (change.isConsumed) pan.pullOn(delta) else pan.pullAt(change.position, delta)
                    }
                }
            }
        }
    } finally {
        pan.endPan()
    }
}

private data class TrackpadStretchFactory(val scope: CoroutineScope, val pan: TrackpadPan) : OverscrollFactory {
    override fun createOverscrollEffect(): OverscrollEffect = TrackpadStretch(scope, pan)
}

/** Stretches its scroll container alone, so what sits on top of it (headers, back buttons) holds still. */
private class TrackpadStretch(scope: CoroutineScope, private val pan: TrackpadPan) : OverscrollEffect {
    private val motion = StretchMotion(scope)
    var bounds = Rect.Zero
        private set

    /** Whether the container scrolls sideways, once it has scrolled at all; a scrollable only scrolls one way. */
    var sideways: Boolean? = null
        private set

    /** Which way the content has no further to go, as the last scroll of this pan found: a sign, or 0 for neither. */
    private var stuck = 0f

    override val isInProgress: Boolean get() = motion.pull != Offset.Zero

    override val node: DelegatableNode = object : Modifier.Node(), LayoutModifierNode, GlobalPositionAwareModifierNode {
        override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints) =
            measurable.measure(constraints).let { content ->
                layout(content.width, content.height) { content.placeWithLayer(0, 0) { stretch(motion.pull) } }
            }

        override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
            bounds = coordinates.boundsInWindow()
            motion.extent = coordinates.size.toSize()
        }

        override fun onAttach() {
            pan.stretches += this@TrackpadStretch
        }

        override fun onDetach() {
            pan.stretches -= this@TrackpadStretch
            pan.held -= this@TrackpadStretch
            pan.stretched.remove(motion)
            motion.reset()
        }
    }

    fun pull(delta: Offset) {
        motion.add(delta)
        pan.stretched += motion
    }

    fun alongAxis(delta: Offset) = if (sideways == true) Offset(delta.x, 0f) else Offset(0f, delta.y)

    fun stuckToward(delta: Offset) = stuck * alongAxis(delta).run { x + y } > 0f

    override fun applyToScroll(delta: Offset, source: NestedScrollSource, performScroll: (Offset) -> Offset): Offset {
        if (delta.x != 0f || delta.y != 0f) sideways = delta.x != 0f
        if (!pan.active || source != NestedScrollSource.UserInput) return performScroll(delta)
        pan.scrolling = this
        pan.held -= this
        val released = motion.releaseAgainst(delta)
        val available = delta - released
        if (available == Offset.Zero) return delta
        // The last hair on its own shows whether the content has just reached its edge, even when it did so exactly.
        val hair = Offset(HAIR.withSign(available.x), HAIR.withSign(available.y)).let(::alongAxis)
        val consumed = performScroll(available - hair)
        val hairLeft = hair - performScroll(hair)
        stuck = hairLeft.x + hairLeft.y
        val leftover = available - hair - consumed + hairLeft
        val taken = delta - leftover
        if (leftover.getDistanceSquared() < 0.25f || pan.pullsBack(leftover)) return taken
        pull(leftover)
        return delta
    }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        motion.release()
        var speed = velocity
        do {
            val left = pan.flingUntilTouched(this) { speed - performFling(speed) }
            // A fling that ran into the edge stretches the content with the speed it had left, as on Android.
            if (left != null) motion.absorb(Offset(left.x, left.y))
            // Let go where the fingers stopped it, a row that snaps still lines up, unless they stop that too.
            speed = Velocity.Zero
        } while (left == null && pan.held.remove(this))
    }

    private companion object {
        const val HAIR = 0.01f
    }
}

private class StretchMotion(private val scope: CoroutineScope) {
    var pull by mutableStateOf(Offset.Zero)
        private set
    private var springJob: Job? = null

    /** The container's size: the furthest a pull still stretches it further. */
    var extent = Size.Zero

    fun add(delta: Offset) {
        springJob?.cancel()
        pull += delta
    }

    fun releaseAgainst(delta: Offset): Offset {
        val used = Offset(oppositePart(pull.x, delta.x), oppositePart(pull.y, delta.y))
        if (used != Offset.Zero) add(used)
        return used
    }

    /** Springs back, first carried on by whatever [velocity] still pulls the same way. */
    fun release(velocity: Offset = Offset.Zero) {
        if (pull == Offset.Zero || springJob?.isActive == true) return
        spring(Offset(alongPart(pull.x, velocity.x), alongPart(pull.y, velocity.y)))
    }

    /** Takes up [velocity], unless a stretch is already springing back and has taken it up. */
    fun absorb(velocity: Offset) {
        if (velocity == Offset.Zero || springJob?.isActive == true) return
        spring(velocity)
    }

    private fun spring(velocity: Offset) {
        springJob = scope.launch {
            val motion = Animatable(pull, Offset.VectorConverter)
            val furthest = Offset(maxOf(extent.width, abs(pull.x)), maxOf(extent.height, abs(pull.y)))
            motion.updateBounds(-furthest, furthest)
            val follow: Animatable<Offset, AnimationVector2D>.() -> Unit = { pull = value }
            val end = motion.animateTo(Offset.Zero, StretchSpring, velocity * ABSORB_VELOCITY, follow).endReason
            // Stretched as far as it goes, it springs back from there.
            if (end == AnimationEndReason.BoundReached) motion.animateTo(Offset.Zero, StretchSpring, block = follow)
        }
    }

    fun reset() {
        springJob?.cancel()
        pull = Offset.Zero
    }
}

// Android's EdgeEffect: the spring a stretch settles on, and how much of a fling's speed goes into the stretch.
private val StretchSpring = spring<Offset>(dampingRatio = 0.98f, stiffness = 608f)
private const val ABSORB_VELOCITY = 13f

private fun alongPart(pull: Float, velocity: Float): Float = if (pull * velocity > 0f) velocity else 0f

private fun oppositePart(pull: Float, delta: Float): Float =
    if (pull * delta < 0f) minOf(abs(pull), abs(delta)).withSign(delta) else 0f

private fun GraphicsLayerScope.stretch(pull: Offset) {
    scaleX = 1f + stretchScale(pull.x, size.width)
    scaleY = 1f + stretchScale(pull.y, size.height)
    transformOrigin = TransformOrigin(if (pull.x >= 0f) 0f else 1f, if (pull.y >= 0f) 0f else 1f)
}

// Android EdgeEffect combines a linear stretch with an exponential pull near the edge.
private fun stretchScale(distance: Float, extent: Float): Float {
    val normalized = (abs(distance) / extent.coerceAtLeast(1f)).coerceAtMost(1f)
    return 0.016f * (normalized + 1f - exp(-normalized * 8.236f))
}
