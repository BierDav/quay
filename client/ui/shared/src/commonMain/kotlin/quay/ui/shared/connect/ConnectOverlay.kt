package quay.ui.shared.connect

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import quay.data.sync.ProfileSyncStore
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** The app's Quay Connect and its controller sheet, shared by the mini player, the title page and the player. */
@Stable
class ConnectHost(val connect: QuayConnect) {
    val sheet = ConnectSheetState()

    /** Opens the controller on the list of devices, e.g. from a title's Play on button. */
    fun openPicker() = sheet.expand()
}

/** The app's [ConnectHost], or null in an app without Connect (previews, tests). */
@Suppress("CompositionLocalAllowlist") // The title page's Play on button and the player reach the one Connect sheet.
val LocalConnectHost = staticCompositionLocalOf<ConnectHost?> { null }

/**
 * Quay Connect over the app: while another device plays, a mini player (bottom right on wide windows, above the
 * navigation bar on phones) that grows into the full controller with a drag or a tap: on a phone the whole
 * screen, on a wide window a sidebar at the right. The sheet is the bar, grown: its shape starts at the bar's
 * bounds, corners and colour, while the bar's content fades out and the sheet's fades in riding its top edge.
 * With nothing playing elsewhere, wide windows show a small Connect button there instead once other devices are
 * online.
 */
@Composable
fun ConnectOverlay(
    host: ConnectHost,
    store: ProfileSyncStore?,
    wide: Boolean,
    modifier: Modifier = Modifier,
    barBottom: Dp = 0.dp,
    cover: @Composable (videoId: String) -> Any? = { rememberConnectArtwork(store, it) },
) {
    val connect = host.connect
    val sheet = host.sheet
    val devices by connect.devices.collectAsStateWithLifecycle()
    val online by connect.online.collectAsStateWithLifecycle()
    val optimistic by connect.optimistic.collectAsStateWithLifecycle()
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(TICK_MS)
            tick++
        }
    }
    LaunchedEffect(sheet) { sheet.run() }
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(sheet, haptics) {
        sheet.click = { haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) }
    }
    // Read so positions advance and optimistic commands show.
    val nowPlaying = remember(devices, optimistic, tick) { connect.nowPlaying() }
    val others = devices.count { it.canPlay && it.id != connect.identity.id }
    val showPill = nowPlaying == null && wide && others > 0
    if (nowPlaying == null && !showPill && sheet.progress <= 0f) return

    // The layers paint their own fill rather than sitting in a Surface, so they set the matching content color.
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        ConnectLayers(
            host = host,
            cover = cover,
            state = OverlayState(nowPlaying, devices, online, others, showPill),
            wide = wide,
            barBottom = barBottom,
            modifier = modifier,
        )
    }
}

/** What the overlay shows this frame. */
private data class OverlayState(
    val nowPlaying: RemotePlayback?,
    val devices: List<quay.api.generated.models.ConnectDevice>,
    val online: Boolean,
    val others: Int,
    val showPill: Boolean,
)

@Composable
private fun ConnectLayers(
    host: ConnectHost,
    cover: @Composable (videoId: String) -> Any?,
    state: OverlayState,
    wide: Boolean,
    barBottom: Dp,
    modifier: Modifier = Modifier,
) {
    val sheet = host.sheet
    val playing = state.nowPlaying
    val look = rememberConnectLook(playing?.let { cover(it.playback.videoId) })
    val played = rememberPlayedFraction(playing)
    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val geometry = remember(constraints.maxWidth, constraints.maxHeight, wide, barBottom, state.showPill, density) {
            ConnectGeometry.of(
                density,
                constraints.maxWidth.toFloat(),
                constraints.maxHeight.toFloat(),
                wide,
                barBottom,
                state.showPill,
            )
        }
        val drag = rememberSheetDrag(sheet, (geometry.bar.top - geometry.sheet.top).coerceAtLeast(1f))
        val progress = sheet.progress
        val rect = geometry.at(progress)
        val corner = lerp(geometry.barCorner, geometry.sheetCorner, progress)
        val fill = lerp(look.tint.container, look.tint.sheet, (progress * 1.6f).coerceAtMost(1f))
        if (progress > 0f) {
            Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = SCRIM_ALPHA * progress))
                    // The sheet's own Collapse button speaks for it; the scrim only catches taps beside it.
                    .clickable(interactionSource = null, indication = null, onClick = sheet::collapse)
                    .clearAndSetSemantics {},
            )
        }
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                clip = true
                shape = RectShape(rect, corner)
                translationY = sheet.bounce.coerceAtLeast(0f)
            }.drawBehind {
                drawRect(fill)
                // The bar fills from the left as playback advances, fading out as the sheet grows.
                val shown = (1f - progress / BAR_FADE).coerceIn(0f, 1f)
                if (playing != null && shown > 0f) {
                    drawRect(
                        look.tint.progress,
                        topLeft = rect.topLeft,
                        size = Size(rect.width * played.floatValue, rect.height),
                        alpha = shown,
                    )
                }
            },
        )
        if (progress > 0f) {
            // On a phone the whole controller drags down to close; its list scrolls first (nested scrolling).
            val layer = SheetLayer(host, state, look, geometry.sheet.size(density), rect, corner)
            if (wide) {
                layer.Draw(headerModifier = drag.modifier)
            } else {
                layer.Draw(modifier = drag.modifier.nestedScroll(drag.scroll))
            }
        }
        if (progress < BAR_FADE_END) {
            BarLayer(host, state, look, geometry.bar.size(density), rect, modifier = drag.modifier)
        }
    }
}

/**
 * How much of [playing] has played, 0 to 1, eased every frame toward where it stands now: smooth between the
 * reports and the overlay's ticks, gliding (not jumping) after a seek.
 */
@Composable
private fun rememberPlayedFraction(playing: RemotePlayback?): MutableFloatState {
    val shown = remember { mutableFloatStateOf(0f) }
    val current by rememberUpdatedState(playing)
    val video = playing?.playback?.videoId
    LaunchedEffect(video) {
        var first = true
        var last = 0L
        while (true) {
            val p = current ?: break
            val at = TimeSource.Monotonic.markNow()
            val base = p
            // Follow this snapshot until the next one arrives.
            while (current === base) {
                val target = base.fractionAt(at.elapsedNow().inWholeMilliseconds / MILLIS)
                if (first) {
                    shown.floatValue = target
                    first = false
                }
                if (base.paused && abs(shown.floatValue - target) < SETTLED) {
                    shown.floatValue = target
                    snapshotFlow { current }.first { it !== base }
                    break
                }
                // An endless animation while it plays: tests (InfiniteAnimationPolicy) pause it instead of hanging.
                withInfiniteAnimationFrameNanos { now ->
                    val dt = if (last == 0L) 0f else (now - last) / 1e9f
                    last = now
                    shown.floatValue += (target - shown.floatValue) * (1f - exp(-dt / EASE_SECONDS))
                }
            }
        }
    }
    return shown
}

private fun RemotePlayback.fractionAt(elapsedSeconds: Double): Float {
    if (durationSeconds <= 0) return 0f
    val position = positionSeconds + if (paused) 0.0 else elapsedSeconds
    return (position / durationSeconds).toFloat().coerceIn(0f, 1f)
}

/** The drag that opens and closes the sheet: on the bar and the sheet itself, and from its scrolling content. */
private class SheetDrag(val modifier: Modifier, val scroll: NestedScrollConnection)

/** The drag that opens and closes [sheet] over a travel of [extent] pixels, with the motion's thresholds. */
@Composable
private fun rememberSheetDrag(sheet: ConnectSheetState, extent: Float): SheetDrag {
    val density = LocalDensity.current
    val origin = remember { TimeSource.Monotonic.markNow() }
    val currentExtent by rememberUpdatedState(extent)
    val state = rememberDraggableState { delta ->
        sheet.drag(delta, currentExtent, origin.elapsedNow().inWholeNanoseconds)
    }
    LaunchedEffect(density) {
        with(density) {
            sheet.detachAt = 144.dp.toPx()
            sheet.attachAt = 112.dp.toPx()
            sheet.flingAt = 500.dp.toPx()
            sheet.bounceLimit = 64.dp.toPx()
        }
    }
    val scroll = remember(sheet) {
        SheetScrollConnection(sheet, { currentExtent }, { origin.elapsedNow().inWholeNanoseconds })
    }
    return SheetDrag(
        Modifier.draggable(state, Orientation.Vertical, onDragStopped = { v -> sheet.release(v, currentExtent) }),
        scroll,
    )
}

/**
 * Lets the open sheet's scrolling content close it: a pull down that the content cannot scroll (it is at its top)
 * moves the sheet instead, and while the sheet is pulled, pushing back up moves the sheet before the content
 * scrolls again. Letting go hands the fling to the sheet, which settles open or closed.
 */
internal class SheetScrollConnection(
    private val sheet: ConnectSheetState,
    private val extent: () -> Float,
    private val now: () -> Long,
) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y >= 0f || !sheet.dragging) return Offset.Zero
        return Offset(0f, sheet.drag(available.y, extent(), now()))
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
        return Offset(0f, sheet.drag(available.y, extent(), now()))
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!sheet.dragging) return Velocity.Zero
        sheet.release(available.y, extent())
        return available
    }
}

/** The controller's content, laid out at the open sheet's size and riding the growing shape's top edge. */
private class SheetLayer(
    val host: ConnectHost,
    val state: OverlayState,
    val look: ConnectLook,
    val size: DpRect,
    val rect: Rect,
    val corner: Float,
) {
    @Composable
    fun Draw(modifier: Modifier = Modifier, headerModifier: Modifier = Modifier) {
        val sheet = host.sheet
        Box(
            Modifier.offset {
                IntOffset(rect.left.roundToInt(), (rect.top + sheet.bounce.coerceAtMost(0f)).roundToInt())
            }
                .size(size.width, size.height)
                .graphicsLayer {
                    alpha = ((sheet.progress - 0.15f) / 0.45f).coerceIn(0f, 1f)
                    clip = true
                    shape = RectShape(Rect(0f, 0f, rect.width, rect.height), corner)
                }
                .then(modifier),
        ) {
            ConnectSheetContent(
                connect = host.connect,
                nowPlaying = state.nowPlaying,
                devices = state.devices,
                online = state.online,
                look = look,
                onCollapse = sheet::collapse,
                dragHandleModifier = headerModifier,
            )
        }
    }
}

/** The mini player (or, with nothing playing elsewhere, the Connect pill), fading as the sheet grows. */
@Composable
private fun BarLayer(
    host: ConnectHost,
    state: OverlayState,
    look: ConnectLook,
    size: DpRect,
    rect: Rect,
    modifier: Modifier = Modifier,
) {
    val sheet = host.sheet
    Box(
        Modifier.offset {
            IntOffset(rect.left.roundToInt(), (rect.top + sheet.bounce.coerceAtLeast(0f)).roundToInt())
        }
            .size(size.width, size.height)
            .graphicsLayer { alpha = (1f - sheet.progress / BAR_FADE).coerceIn(0f, 1f) }
            .then(modifier),
    ) {
        val playing = state.nowPlaying
        if (playing != null) {
            ConnectBar(host.connect, playing, look, onExpand = sheet::expand)
        } else {
            ConnectPill(state.others, onClick = sheet::expand)
        }
    }
}

private fun Rect.size(density: Density) = with(density) { DpRect(width.toDp(), height.toDp()) }

private data class DpRect(val width: Dp, val height: Dp)

/** A rounded rectangle at [rect] within the layer, drawn as the sheet's outline. */
private class RectShape(private val rect: Rect, private val corner: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        if (corner <= 0f) {
            Outline.Rectangle(rect)
        } else {
            Outline.Rounded(RoundRect(rect, CornerRadius(corner)))
        }
}

/** Where the bar sits and where the sheet opens to, in pixels. */
internal data class ConnectGeometry(val bar: Rect, val sheet: Rect, val barCorner: Float, val sheetCorner: Float) {
    fun at(progress: Float) = Rect(
        lerp(bar.left, sheet.left, progress),
        lerp(bar.top, sheet.top, progress),
        lerp(bar.right, sheet.right, progress),
        lerp(bar.bottom, sheet.bottom, progress),
    )

    companion object {
        fun of(density: Density, width: Float, height: Float, wide: Boolean, barBottom: Dp, pill: Boolean) =
            with(density) {
                if (wide) {
                    val margin = 16.dp.toPx()
                    val barWidth = if (pill) 232.dp.toPx() else minOf(380.dp.toPx(), width - 2 * margin)
                    val barHeight = if (pill) 48.dp.toPx() else 72.dp.toPx()
                    val sheetWidth = minOf(400.dp.toPx(), width - 24.dp.toPx())
                    ConnectGeometry(
                        bar = Rect(
                            width - margin - barWidth,
                            height - margin - barHeight,
                            width - margin,
                            height - margin,
                        ),
                        sheet = Rect(
                            width - 12.dp.toPx() - sheetWidth,
                            12.dp.toPx(),
                            width - 12.dp.toPx(),
                            height - 12.dp.toPx(),
                        ),
                        barCorner = if (pill) barHeight / 2 else 20.dp.toPx(),
                        sheetCorner = 28.dp.toPx(),
                    )
                } else {
                    val margin = 8.dp.toPx()
                    val barHeight = 64.dp.toPx()
                    val bottom = height - barBottom.toPx() - margin
                    ConnectGeometry(
                        bar = Rect(margin, bottom - barHeight, width - margin, bottom),
                        sheet = Rect(0f, 0f, width, height),
                        barCorner = 20.dp.toPx(),
                        sheetCorner = 0f,
                    )
                }
            }
    }
}

private const val TICK_MS = 500L
private const val SCRIM_ALPHA = 0.4f
private const val BAR_FADE = 0.3f
private const val BAR_FADE_END = 0.4f
private const val MILLIS = 1_000.0
private const val EASE_SECONDS = 0.18f
private const val SETTLED = 0.0005f
