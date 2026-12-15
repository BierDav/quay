package quay.desktop

import androidx.compose.animation.core.Animatable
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.withSign

@Composable
internal fun DesktopOverscroll(content: @Composable (Modifier, () -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    val pan = remember(scope) { TrackpadPan(scope) }
    val factory = remember(scope, pan) { TrackpadStretchFactory(scope, pan) }
    CompositionLocalProvider(LocalOverscrollFactory provides factory) {
        content(Modifier.clipToBounds().graphicsLayer { stretch(pan.edge.pull) }.trackpadEdges(pan), pan::end)
    }
}

private class TrackpadPan(scope: CoroutineScope) {
    val edge = StretchMotion(scope)
    var active = false
    val stretched = mutableSetOf<StretchMotion>()

    fun end() {
        active = false
        edge.release()
        stretched.forEach(StretchMotion::release)
        stretched.clear()
    }
}

private fun Modifier.trackpadEdges(pan: TrackpadPan): Modifier = pointerInput(pan) {
    try {
        awaitPointerEventScope {
            while (true) {
                val type = awaitPointerEvent(PointerEventPass.Initial).type
                if (type == PointerEventType.PanStart || type == PointerEventType.PanMove) pan.active = true
                val event = awaitPointerEvent(PointerEventPass.Final)
                when (type) {
                    PointerEventType.PanStart -> pan.edge.reset()

                    PointerEventType.PanEnd -> pan.end()

                    PointerEventType.PanMove -> {
                        val change = event.changes.firstOrNull() ?: continue
                        if (change.isConsumed) {
                            pan.edge.release()
                        } else {
                            // Desktop scrollables skip events directed beyond an already reached edge.
                            val delta = -change.panOffset
                            pan.edge.add(if (abs(delta.x) > abs(delta.y)) Offset(delta.x, 0f) else Offset(0f, delta.y))
                        }
                    }
                }
            }
        }
    } finally {
        pan.end()
        pan.edge.reset()
    }
}

private data class TrackpadStretchFactory(val scope: CoroutineScope, val pan: TrackpadPan) : OverscrollFactory {
    override fun createOverscrollEffect(): OverscrollEffect = TrackpadStretch(scope, pan)
}

private class TrackpadStretch(scope: CoroutineScope, private val pan: TrackpadPan) : OverscrollEffect {
    private val motion = StretchMotion(scope)

    override val isInProgress: Boolean get() = motion.pull != Offset.Zero

    override val node: DelegatableNode = object : Modifier.Node(), LayoutModifierNode {
        override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints) =
            measurable.measure(constraints).let { content ->
                layout(content.width, content.height) { content.placeWithLayer(0, 0) { stretch(motion.pull) } }
            }

        override fun onDetach() {
            pan.stretched.remove(motion)
            motion.reset()
        }
    }

    override fun applyToScroll(delta: Offset, source: NestedScrollSource, performScroll: (Offset) -> Offset): Offset {
        if (!pan.active || source != NestedScrollSource.UserInput) return performScroll(delta)
        val released = motion.releaseAgainst(delta)
        val available = delta - released
        val consumed = performScroll(available)
        val leftover = available - consumed
        if (leftover.getDistanceSquared() < 0.25f) return consumed + released
        motion.add(leftover)
        pan.stretched += motion
        return delta
    }

    override suspend fun applyToFling(velocity: Velocity, performFling: suspend (Velocity) -> Velocity) {
        motion.release()
        performFling(velocity)
    }
}

private class StretchMotion(private val scope: CoroutineScope) {
    var pull by mutableStateOf(Offset.Zero)
        private set
    private var springJob: Job? = null

    fun add(delta: Offset) {
        springJob?.cancel()
        pull += delta
    }

    fun releaseAgainst(delta: Offset): Offset {
        val used = Offset(oppositePart(pull.x, delta.x), oppositePart(pull.y, delta.y))
        if (used != Offset.Zero) add(used)
        return used
    }

    fun release() {
        if (pull == Offset.Zero || springJob?.isActive == true) return
        springJob = scope.launch {
            Animatable(pull, Offset.VectorConverter).animateTo(
                Offset.Zero,
                animationSpec = spring(dampingRatio = 0.98f, stiffness = 608f),
            ) {
                pull = value
            }
        }
    }

    fun reset() {
        springJob?.cancel()
        pull = Offset.Zero
    }
}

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
