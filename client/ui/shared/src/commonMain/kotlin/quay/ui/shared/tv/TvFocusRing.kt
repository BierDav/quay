package quay.ui.shared.tv

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusTargetModifierNode
import androidx.compose.ui.focus.getFocusedRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The ring around the focused item: its width, its gap to the item, and the dark halo that keeps it visible. */
private val RING_WIDTH = 3.dp
private val RING_GAP = 4.dp
private val RING_HALO = 2.dp
private val RING_CORNER = 14.dp

/** How far the ring reaches past the item it goes around. */
internal val RingReach = RING_GAP + RING_WIDTH + RING_HALO

/**
 * Items at most this tall or wide get a fully round ring (pills, round icon buttons); bigger ones rounded corners. An
 * item with another shape says so with [tvRingShape].
 */
private val ROUND_RING_MAX = 64.dp

/** A focused item that covers this much of the screen both ways (the player's video) gets no ring. */
private const val FULL_SCREEN_SHARE = 0.99f

/**
 * After a key press the ring follows focus every frame until it has held still for [SETTLE_FRAMES] frames, for at
 * most [AWAKE_FRAMES] (a second at 60 Hz); otherwise it looks every [IDLE_LOOK_MS]. While the item shows focus itself
 * ([TvFocusHost.ownFocus]) it doesn't look at all, not even after a key press. Each frame it asks for is a frame the
 * TV's browser draws whole, so it asks for no more than it needs.
 */
private const val SETTLE_FRAMES = 6
private const val AWAKE_FRAMES = 60
private const val IDLE_LOOK_MS = 500L

/** How briskly the ring travels to the next item. */
private const val RING_SPRING = Spring.StiffnessMediumLow

/** Where the ring goes: around [rect], whose own corners have the radius [corner]. */
private data class RingPlace(val rect: Rect, val corner: Float)

/**
 * The ring around the focused item, drawn over everything at the root, so every focusable item of the shared screens
 * shows focus the same way without drawing it itself; none while the item shows focus itself ([tvShowsOwnFocus]).
 * Compose doesn't say when the focused item moves, so the ring looks every frame after each key press until focus has
 * come to rest (gliding from item to item as the remote moves it), and twice a second otherwise.
 */
@Stable
internal class FocusRing(private val host: TvFocusHost) {
    /** The ring goes around what has focus under this one, whose bounds are the screen to it. */
    private var under: FocusTargetModifierNode? = null
    var onRoot = false
    private val wakes = Channel<Boolean>(Channel.CONFLATED)
    private val bounds = Animatable(Rect.Zero, Rect.VectorConverter)
    private val corner = Animatable(0f)
    private var shown by mutableStateOf(false)
    private var target: RingPlace? = null
    private var travel: Job? = null

    /** Shows what has focus under [target]. */
    fun watch(target: FocusTargetModifierNode) {
        under = target
    }

    fun release() {
        under = null
    }

    /** Something may have moved focus; [glide] when it was the remote, so the ring travels to the next item. */
    fun wake(glide: Boolean) {
        wakes.trySend(glide)
    }

    suspend fun follow() = coroutineScope {
        target = null
        travel = null
        var glide = false
        while (true) {
            if (host.ownFocus == 0) settle(glide)
            glide = if (host.ownFocus > 0) {
                // There is no ring to place, whatever the remote does. Under a menu or a dialog theirs looks already:
                // two that take turns would keep a slow TV drawing without a pause.
                place(null, glide = false)
                wakes.receive()
            } else {
                withTimeoutOrNull(IDLE_LOOK_MS) { wakes.receive() } ?: false
            }
        }
    }

    /** Looks every frame until what has focus has come to rest, and takes the ring there. */
    private suspend fun CoroutineScope.settle(glideThere: Boolean) {
        var glide = glideThere
        var frames = 0
        var still = 0
        while (frames < AWAKE_FRAMES && (still < SETTLE_FRAMES || travel?.isActive == true)) {
            if (host.ownFocus > 0) return
            frames++
            still++
            val next = withFrameNanos { measure() }
            wakes.tryReceive().getOrNull()?.let {
                glide = glide || it
                still = 0
            }
            if (next != target) {
                still = 0
                place(next, glide)
            }
        }
    }

    private suspend fun CoroutineScope.place(next: RingPlace?, glide: Boolean) {
        target = next
        travel?.cancel()
        travel = null
        when {
            next == null -> shown = false

            shown && glide -> travel = launch {
                launch { corner.animateTo(next.corner, spring(stiffness = RING_SPRING)) }
                bounds.animateTo(next.rect, spring(stiffness = RING_SPRING))
            }

            else -> {
                corner.snapTo(next.corner)
                bounds.snapTo(next.rect)
                shown = true
            }
        }
    }

    private fun measure(): RingPlace? {
        val target = under.takeUnless { onRoot || host.ownFocus > 0 } ?: return null
        val item = target.getFocusedRect() ?: return null
        val screen = target.requireLayoutCoordinates()
        if (item.isEmpty || item.covers(screen.size.toSize())) return null
        val frame = host.ringFrame
        val around = frame?.coordinates?.takeIf { it.isAttached }
            ?.let { screen.localBoundingBoxOf(it, clipBounds = false) }
        return with(target.requireDensity()) {
            if (frame == null || around == null) {
                val round = minOf(item.width, item.height) <= ROUND_RING_MAX.toPx()
                RingPlace(item, cornerOf(item, if (round) Dp.Infinity else RING_CORNER))
            } else {
                val x = frame.horizontalPadding.toPx()
                val y = frame.verticalPadding.toPx()
                val padded = Rect(around.left - x, around.top - y, around.right + x, around.bottom + y)
                RingPlace(padded, cornerOf(padded, frame.corner))
            }
        }
    }

    fun draw(scope: DrawScope) = with(scope) {
        if (shown) drawRing(bounds.value, corner.value)
    }
}

/** [corner] in pixels, but never more than makes the shorter side of [rect] a half circle. */
private fun Density.cornerOf(rect: Rect, corner: Dp): Float = minOf(corner.toPx(), minOf(rect.width, rect.height) / 2)

/** The ring around [rect], [RING_GAP] away on every side and around its corners, which have the radius [corner]. */
private fun DrawScope.drawRing(rect: Rect, corner: Float) {
    val width = RING_WIDTH.toPx()
    val halo = RING_HALO.toPx()
    val out = RING_GAP.toPx() + width / 2
    // Never past the screen's edge: an item as wide as the screen gets it inside. Whatever scrolls leaves room for it
    // ([tvSnapScroll]).
    val edge = width / 2 + halo
    val screen = Rect(edge, edge, size.width - edge, size.height - edge)
    val ring = rect.inflate(out).intersect(screen)
    val radius = CornerRadius(corner + out)
    // The halo runs along both sides of the white line, so the ring reads on bright artwork and dark pages alike.
    drawRoundRect(Color.Black.copy(alpha = 0.55f), ring.topLeft, ring.size, radius, Stroke(width + 2 * halo))
    drawRoundRect(Color.White, ring.topLeft, ring.size, radius, Stroke(width))
}

private fun Rect.covers(screen: Size): Boolean =
    width >= screen.width * FULL_SCREEN_SHARE && height >= screen.height * FULL_SCREEN_SHARE
