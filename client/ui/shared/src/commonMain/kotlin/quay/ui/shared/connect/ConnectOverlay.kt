package quay.ui.shared.connect

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.lerp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.api.generated.models.ConnectDevice
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_open
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** The app's Quay Connect, its phone controller and device menu, shared by the bar, the title page and the player. */
@Stable
class ConnectHost(val connect: QuayConnect) {
    val sheet = ConnectSheetState()

    /** Whether the device menu is open. */
    var menuOpen by mutableStateOf(false)

    /** Whether the overlay is laid out for a wide window, where the device menu stands in for the controller. */
    internal var wide = false

    /** Opens the list of devices, e.g. from a title's Play on button: the menu on wide windows, else the controller. */
    fun openPicker() {
        if (wide) menuOpen = true else sheet.expand()
    }
}

/** The app's [ConnectHost], or null in an app without Connect (previews, tests). */
@Suppress("CompositionLocalAllowlist") // The title page's Play on button and the player reach the one Connect sheet.
val LocalConnectHost = staticCompositionLocalOf<ConnectHost?> { null }

/**
 * Quay Connect over the app. While another device plays, a bar shows it: the show's cover and colour, what plays,
 * a fill that grows with playback (drag it sideways to seek), the device as a menu of every device, and play/pause.
 *
 * On a wide window the bar sits at the bottom right and holds everything; with nothing playing elsewhere a device
 * menu stands there alone once other devices are online. On a phone the bar sits above the navigation bar and grows
 * into the full controller with a tap or an upward drag, its cover, title and fill carried into it.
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
    SideEffect { host.wide = wide }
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
    val motion = MaterialTheme.motionScheme
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    LaunchedEffect(sheet, haptics, motion, density) {
        sheet.click = { haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) }
        sheet.spec = motion.defaultSpatialSpec()
        with(density) {
            sheet.flingAt = FLING_AT.toPx()
            sheet.bounceLimit = BOUNCE_LIMIT.toPx()
        }
    }
    // Read so positions advance and optimistic commands show.
    val nowPlaying = remember(devices, optimistic, tick) { connect.nowPlaying() }
    // What left keeps showing while it slides away.
    val last = remember { mutableStateOf<RemotePlayback?>(null) }
    SideEffect { if (nowPlaying != null) last.value = nowPlaying }
    val shown = nowPlaying ?: last.value
    val others = devices.count { it.canPlay && it.id != connect.identity.id }
    val state = OverlayState(nowPlaying, shown, devices, online, showChip = others > 0 || host.menuOpen)
    val look = rememberConnectLook(shown?.let { cover(it.playback.videoId) })
    val seek = remember { SeekDrag() }
    val fillState = rememberBarFill(shown, seek)
    val fill = { fillState.value }
    // One device menu at a time: the bar's while something plays elsewhere, else the wide window's own.
    val bar = BarState(devices, online, seek, ownsMenu = !wide || nowPlaying != null)

    // The layers paint their own fill rather than sitting in a Surface, so they set the matching content color.
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        if (wide) {
            WideLayers(host, state, bar, look, fill, modifier)
        } else {
            PhoneLayers(host, state, bar, look, fill, barBottom, modifier)
        }
    }
}

/** What the overlay shows this frame: [nowPlaying] plays elsewhere now; [shown] also covers one sliding away. */
internal class OverlayState(
    val nowPlaying: RemotePlayback?,
    val shown: RemotePlayback?,
    val devices: List<ConnectDevice>,
    val online: Boolean,
    val showChip: Boolean,
)

/** The devices the bar's menu lists, the drag that seeks, and whether the bar's chip opens the menu now. */
internal class BarState(
    val devices: List<ConnectDevice>,
    val online: Boolean,
    val seek: SeekDrag,
    val ownsMenu: Boolean = true,
)

/**
 * A drag seeking on the bar: [fraction] while the finger is down, then [released] until the device catches up. Both
 * belong to the device and video the drag started on ([owner]); when that changes they are dropped.
 */
@Stable
internal class SeekDrag {
    var fraction by mutableStateOf<Float?>(null)
    var released by mutableStateOf<Float?>(null)
    var owner: String? = null

    /** Drops the drag and the hold unless they belong to [key]. */
    fun keep(key: String?) {
        if (owner == key) return
        fraction = null
        released = null
        owner = null
    }
}

/** What a seek belongs to: this device playing this video. */
internal fun RemotePlayback.seekKey(): String = "${device.id}/${playback.videoId}"

/** The bar's actions on a drag: seeking sideways, and on a phone, moving the controller up and down. */
internal class BarGestures(
    val onSeekStart: () -> Unit,
    val onSeek: (fractionDelta: Float) -> Unit,
    val onSeekEnd: () -> Unit,
    val onSeekCancel: () -> Unit = {},
    val onVertical: ((delta: Float) -> Unit)? = null,
    val onVerticalEnd: ((velocity: Float) -> Unit)? = null,
)

/**
 * The bar's drags, locked to the axis of their first [AXIS_LOCK] of movement so they never fight: sideways seeks,
 * up and down (on a phone) moves the controller. Once a drag picks its axis it takes the pointer, so the bar's
 * buttons under the finger don't also fire; a tap without a drag still reaches them.
 */
internal fun Modifier.barGestures(gestures: () -> BarGestures): Modifier = pointerInput(Unit) {
    val lock = AXIS_LOCK.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val drag = AxisDrag(gestures(), lock, size.width.toFloat())
        drag.start(down)
        var finished = false
        try {
            var going = true
            while (going) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                going = change != null && change.pressed && drag.move(change)
            }
            finished = true
        } finally {
            // Also when the handler goes away mid-drag: the controller settles rather than staying half open.
            drag.end(cancelled = !finished)
        }
    }
}

/** One drag on the bar: it gathers movement until [lock], then picks its axis and keeps to it. */
private class AxisDrag(private val gestures: BarGestures, private val lock: Float, private val width: Float) {
    private val tracker = VelocityTracker()
    private var moved = Offset.Zero
    private var axis: Orientation? = null

    /** Set once the drag turned out not to be the bar's: vertical where only seeking is wanted. */
    private var abandoned = false

    fun start(down: PointerInputChange) = tracker.addPosition(down.uptimeMillis, down.position)

    /** Takes [change]; false once the drag is not the bar's (someone else consumed it, or it went the other way). */
    fun move(change: PointerInputChange): Boolean {
        if (axis == null && change.isConsumed) return false
        tracker.addPointerInputChange(change)
        val delta = change.positionChange()
        val step = if (axis == null) pick(delta) else along(delta)
        if (step != null) {
            if (axis == Orientation.Horizontal) gestures.onSeek(step / width) else gestures.onVertical?.invoke(step)
            change.consume()
        }
        return !abandoned
    }

    /** Past the lock: the axis most of the movement so far took, and all of that movement along it. */
    private fun pick(delta: Offset): Float? {
        moved += delta
        if (moved.getDistance() < lock) return null
        val horizontal = abs(moved.x) >= abs(moved.y)
        if (!horizontal && gestures.onVertical == null) {
            abandoned = true
            return null
        }
        axis = if (horizontal) Orientation.Horizontal else Orientation.Vertical
        if (horizontal) gestures.onSeekStart()
        return along(moved)
    }

    private fun along(offset: Offset) = if (axis == Orientation.Horizontal) offset.x else offset.y

    fun end(cancelled: Boolean) {
        when (axis) {
            Orientation.Horizontal -> if (cancelled) gestures.onSeekCancel() else gestures.onSeekEnd()

            Orientation.Vertical ->
                gestures.onVerticalEnd?.invoke(if (cancelled) 0f else tracker.calculateVelocity().y)

            null -> Unit
        }
    }
}

/** Seeking on the bar: the fill follows the finger and, let go, [QuayConnect.seek] goes to the device. */
@Composable
private fun rememberSeekGestures(
    connect: QuayConnect,
    playing: RemotePlayback?,
    seek: SeekDrag,
    fill: () -> Float,
    onVertical: ((Float) -> Unit)? = null,
    onVerticalEnd: ((Float) -> Unit)? = null,
): State<BarGestures> {
    val current by rememberUpdatedState(playing)
    return rememberUpdatedState(
        BarGestures(
            onSeekStart = {
                val target = current
                if (target != null && target.durationSeconds > 0) {
                    seek.owner = target.seekKey()
                    seek.fraction = fill()
                }
            },
            onSeek = { d -> seek.fraction?.let { seek.fraction = (it + d).coerceIn(0f, 1f) } },
            onSeekEnd = {
                val to = seek.fraction
                // What plays now, not what the bar still shows: a bar sliding away after playback ended keeps the
                // old playback on screen, and a seek must not reach a device that has stopped.
                val target = connect.nowPlaying()
                // Another device or video since the drag began: its fraction means nothing there.
                if (to != null && target != null && target.seekKey() == seek.owner) {
                    seek.released = to
                    connect.seek(target.device, to * target.durationSeconds)
                }
                seek.fraction = null
            },
            onSeekCancel = { seek.fraction = null },
            onVertical = onVertical,
            onVerticalEnd = onVerticalEnd,
        ),
    )
}

/**
 * How much of [playing] the bar's fill shows, 0 to 1. It follows playback every frame; while a drag seeks it
 * follows the finger, and after a seek it holds the target until the device's state arrives. A jump (another
 * title, a seek from elsewhere) settles on the theme's spatial spring instead of cutting.
 */
@Composable
private fun rememberBarFill(playing: RemotePlayback?, seek: SeekDrag): State<Float> {
    val fill = remember { Animatable(0f) }
    val current by rememberUpdatedState(playing)
    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val key = playing?.seekKey()
    LaunchedEffect(key) {
        seek.keep(key)
        val follower = FillFollower(fill, seek, spec, this)
        while (true) {
            val base = current ?: break
            follower.follow(base) { current }
            // The device's state moved on: a seek is either confirmed or overtaken by now.
            seek.released = null
        }
    }
    return fill.asState()
}

/** Moves a bar's [fill] along with one playback state after another, frame by frame. */
private class FillFollower(
    private val fill: Animatable<Float, *>,
    private val seek: SeekDrag,
    private val spec: AnimationSpec<Float>,
    private val scope: CoroutineScope,
) {
    private var first = true
    private var settling: Job? = null

    /** Follows [base] until [current] is another state. */
    suspend fun follow(base: RemotePlayback, current: () -> RemotePlayback?) {
        val at = TimeSource.Monotonic.markNow()
        while (current() === base) {
            val target = step(base, at.elapsedNow().inWholeMilliseconds / MILLIS)
            if (still(base, target)) {
                snapshotFlow { current() to seek.fraction }.first { it.first !== base || it.second != null }
            } else {
                // An endless animation while it plays: tests (InfiniteAnimationPolicy) pause it instead of hanging.
                withInfiniteAnimationFrameNanos { }
            }
        }
    }

    /** One frame: the finger, a seek's target, or where playback stands; a jump springs there. */
    private suspend fun step(base: RemotePlayback, elapsed: Double): Float {
        val scrub = seek.fraction
        val target = scrub ?: seek.released ?: base.fractionAt(elapsed)
        when {
            first -> fill.snapTo(target).also { first = false }
            scrub != null -> settling?.cancel().also { fill.snapTo(scrub) }
            settling?.isActive == true -> Unit
            abs(target - fill.value) > JUMP -> settling = scope.launch { fill.animateTo(target, spec) }
            else -> fill.snapTo(target)
        }
        return target
    }

    /** Paused and settled: nothing moves until playback or a drag does. */
    private fun still(base: RemotePlayback, target: Float) =
        base.paused && seek.fraction == null && settling?.isActive != true && abs(fill.value - target) < SETTLED
}

private fun RemotePlayback.fractionAt(elapsedSeconds: Double): Float {
    if (durationSeconds <= 0) return 0f
    val position = positionSeconds + if (paused) 0.0 else elapsedSeconds
    return (position / durationSeconds).toFloat().coerceIn(0f, 1f)
}

/**
 * The bar's fill in [bounds]: the show's tint, the played part from the left in a lighter tint, and while a drag
 * seeks, an edge at the finger that grows to the bar's height ([edge] 0 to 1).
 */
internal fun DrawScope.drawBarFill(look: ConnectLook, fraction: Float, edge: Float, bounds: Rect, alpha: Float = 1f) {
    drawRect(
        look.tint.progress,
        topLeft = bounds.topLeft,
        size = Size(bounds.width * fraction, bounds.height),
        alpha = alpha,
    )
    if (edge > 0f) {
        val width = EDGE_WIDTH.toPx()
        val height = bounds.height * edge
        drawRect(
            look.tint.accent,
            topLeft = Offset(bounds.left + bounds.width * fraction - width / 2, bounds.center.y - height / 2),
            size = Size(width, height),
            alpha = alpha,
        )
    }
}

/** Wide windows: the bar at the bottom right, or with nothing playing elsewhere, the device menu on its own. */
@Composable
private fun WideLayers(
    host: ConnectHost,
    state: OverlayState,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    // The menu belongs to the chip it opened from: when the other one takes over, it closes.
    val barShown = state.nowPlaying != null
    val anchor = remember { booleanArrayOf(barShown) }
    LaunchedEffect(barShown) {
        if (anchor[0] != barShown) host.menuOpen = false
        anchor[0] = barShown
    }
    Box(modifier.fillMaxSize().padding(WIDE_MARGIN), contentAlignment = Alignment.BottomEnd) {
        AnimatedVisibility(
            visible = state.nowPlaying != null,
            enter = slideInVertically(motion.defaultSpatialSpec()) { it * 2 } + fadeIn(motion.defaultEffectsSpec()),
            exit = slideOutVertically(motion.defaultSpatialSpec()) { it * 2 } + fadeOut(motion.fastEffectsSpec()),
        ) {
            state.shown?.let { WideBar(host, it, bar, look, fill) }
        }
        AnimatedVisibility(
            visible = state.nowPlaying == null && state.showChip,
            enter = scaleIn(motion.defaultSpatialSpec(), initialScale = 0.6f, transformOrigin = BOTTOM_END) +
                fadeIn(motion.defaultEffectsSpec()),
            exit = scaleOut(motion.fastSpatialSpec(), targetScale = 0.6f, transformOrigin = BOTTOM_END) +
                fadeOut(motion.fastEffectsSpec()),
        ) {
            val label =
                state.devices.firstOrNull { it.active }
                    ?: state.devices.firstOrNull { it.id == host.connect.identity.id }
            DeviceChip(
                host,
                bar,
                MaterialTheme.colorScheme.primary,
                standalone = true,
                label = label,
                ownsMenu = !barShown,
            )
        }
    }
}

/** The wide bar: everything about what plays elsewhere, in one place, lifting a little while a drag seeks. */
@Composable
private fun WideBar(host: ConnectHost, playing: RemotePlayback, bar: BarState, look: ConnectLook, fill: () -> Float) {
    val sizes = BarSizes.Wide
    val motion = MaterialTheme.motionScheme
    val seeking = bar.seek.fraction != null
    val lift by animateFloatAsState(if (seeking) 1f else 0f, motion.defaultSpatialSpec(), label = "lift")
    val gestures = rememberSeekGestures(host.connect, playing, bar.seek, fill)
    val stagger = rememberStagger(Unit)
    val shape = RoundedCornerShape(sizes.corner)
    Column(horizontalAlignment = Alignment.End) {
        SeekBubbleRow(playing, bar.seek, Modifier.width(WIDE_BAR_WIDTH))
        Box(
            Modifier.size(WIDE_BAR_WIDTH, sizes.height)
                .graphicsLayer {
                    val scale = 1f + LIFT_SCALE * lift
                    scaleX = scale
                    scaleY = scale
                    shadowElevation = (2f + 6f * lift) * density
                    this.shape = shape
                    clip = true
                }
                .background(look.tint.container)
                .drawBehind {
                    drawBarFill(look, fill(), lift, Rect(Offset.Zero, size))
                }
                .barGestures { gestures.value }
                .testTag(BAR_TAG),
        ) {
            ConnectBar(host, playing, bar, look, sizes, stagger = stagger)
        }
    }
}

/** While a drag seeks: the time it seeks to, in a bubble above the bar that follows the finger. */
@Composable
private fun SeekBubbleRow(playing: RemotePlayback, seek: SeekDrag, modifier: Modifier = Modifier) {
    val motion = MaterialTheme.motionScheme
    val fraction = seek.fraction
    // Where the bubble last was, so it fades out there rather than at the bar's start.
    val held = remember { FloatArray(1) }
    if (fraction != null) held[0] = fraction
    val last = held[0]
    Layout(
        content = {
            AnimatedVisibility(
                visible = fraction != null,
                enter = scaleIn(motion.fastSpatialSpec(), initialScale = 0.6f) + fadeIn(motion.fastEffectsSpec()),
                exit = scaleOut(motion.fastSpatialSpec(), targetScale = 0.6f) + fadeOut(motion.fastEffectsSpec()),
            ) {
                SeekBubble(formatPlaybackTime(last * playing.durationSeconds))
            }
        },
        modifier = modifier.padding(bottom = 8.dp),
    ) { measurables, constraints ->
        // Hidden, AnimatedVisibility emits nothing.
        val bubble = measurables.firstOrNull()?.measure(constraints.copy(minWidth = 0))
            ?: return@Layout layout(constraints.maxWidth, 0) {}
        val x = (last * constraints.maxWidth - bubble.width / 2)
            .roundToInt().coerceIn(0, (constraints.maxWidth - bubble.width).coerceAtLeast(0))
        layout(constraints.maxWidth, bubble.height) { bubble.place(x, 0) }
    }
}

/**
 * The phone: the bar above the navigation bar, springing up from the bottom edge when something starts playing
 * elsewhere, and growing into the full-screen controller. The sheet is the bar, grown: its shape starts at the
 * bar's bounds, corners and colour; the cover and title ride from the bar to their places in the sheet.
 */
@Composable
private fun PhoneLayers(
    host: ConnectHost,
    state: OverlayState,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    barBottom: Dp,
    modifier: Modifier = Modifier,
) {
    val sheet = host.sheet
    val motion = MaterialTheme.motionScheme
    val present = state.nowPlaying != null || sheet.progress > 0f
    val arrival = remember { Animatable(0f) }
    LaunchedEffect(present) { arrival.animateTo(if (present) 1f else 0f, motion.defaultSpatialSpec()) }
    if (!present && arrival.value <= 0f) return
    val shared = remember { SharedBounds() }
    BoxWithConstraints(modifier.fillMaxSize().onGloballyPositioned { shared.origin = it.positionInRoot() }) {
        val density = LocalDensity.current
        val geometry = remember(constraints.maxWidth, constraints.maxHeight, barBottom, density) {
            ConnectGeometry.phone(density, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), barBottom)
        }
        val extent = (geometry.bar.top - geometry.sheet.top).coerceAtLeast(1f)
        val drag = rememberSheetDrag(sheet, extent)
        val progress = sheet.progress
        val rect = geometry.at(progress)
        val corner = lerp(geometry.barCorner, geometry.sheetCorner, progress)
        // Below the screen's bottom edge until it arrives; the spring's overshoot lifts it a touch past its place.
        val away = (1f - arrival.value) * (constraints.maxHeight - geometry.bar.top)
        if (progress > 0f) Scrim(progress, sheet::collapse)
        // While a drag seeks, the fill's edge rises to the bar's height.
        val edge by animateFloatAsState(
            if (bar.seek.fraction != null) 1f else 0f,
            motion.defaultSpatialSpec(),
            label = "edge",
        )
        SheetBackdrop(look, rect, corner, progress, sheet.bounce.coerceAtLeast(0f) + away, edge) {
            if (state.shown != null) fill() else null
        }
        if (progress > 0f) {
            SheetLayer(host, state, look, geometry.sheet.size(density), rect, corner, shared)
                .Draw(drag.modifier.nestedScroll(drag.scroll))
        }
        val playing = state.shown
        if (playing != null && sheet.showsBar()) {
            PhoneBar(host, playing, bar, look, fill, geometry, rect, away, shared)
        }
        if (playing != null && progress > 0f && progress < 1f) SharedLayer(shared, playing, look, progress)
    }
}

/**
 * The growing shape at [rect]: the bar's tint turning into the sheet's, and while it is still a bar, the fill from
 * the left ([fill] gives null with nothing to show), its [edge] rising while a drag seeks.
 */
@Composable
private fun SheetBackdrop(
    look: ConnectLook,
    rect: Rect,
    corner: Float,
    progress: Float,
    offset: Float,
    edge: Float,
    fill: () -> Float?,
) {
    val sheetFill = lerp(look.tint.container, look.tint.sheet, (progress * 1.6f).coerceAtMost(1f))
    Box(
        Modifier.fillMaxSize().graphicsLayer {
            clip = true
            shape = RectShape(rect, corner)
            translationY = offset
        }.drawBehind {
            drawRect(sheetFill)
            // The bar's fill fades out as the sheet grows.
            val shown = (1f - progress / BAR_FADE).coerceIn(0f, 1f)
            val fraction = fill()
            if (fraction != null && shown > 0f) drawBarFill(look, fraction, edge, rect, shown)
        },
    )
}

/** Whether the phone's bar is there: until the sheet has grown past it, and while a drag that began on it goes on, so
 * its handler sees the release. */
private fun ConnectSheetState.showsBar() = progress < BAR_FADE_END || dragging

@Composable
private fun Scrim(progress: Float, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = SCRIM_ALPHA * progress))
            // The sheet's own Collapse button speaks for it; the scrim only catches taps beside it.
            .clickable(interactionSource = null, indication = null, onClick = onClick)
            .clearAndSetSemantics {},
    )
}

/** The phone's bar: a tap or an upward drag opens the controller, a sideways drag seeks. */
@Composable
private fun PhoneBar(
    host: ConnectHost,
    playing: RemotePlayback,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    geometry: ConnectGeometry,
    rect: Rect,
    away: Float,
    shared: SharedBounds,
) {
    val sheet = host.sheet
    val density = LocalDensity.current
    val sizes = BarSizes.Phone
    val extent = (geometry.bar.top - geometry.sheet.top).coerceAtLeast(1f)
    val gestures = rememberSeekGestures(
        host.connect,
        playing,
        bar.seek,
        fill,
        onVertical = { dy -> sheet.drag(dy, extent) },
        onVerticalEnd = { v -> sheet.release(v, extent) },
    )
    val stagger = rememberStagger(Unit)
    val size = geometry.bar.size(density)
    // One box over the overlay, so the bar and its bubble keep the overlay's coordinates.
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.offset {
                IntOffset(rect.left.roundToInt(), (rect.top + sheet.bounce.coerceAtLeast(0f) + away).roundToInt())
            }
                .size(size.width, size.height)
                .graphicsLayer { alpha = (1f - sheet.progress / BAR_FADE).coerceIn(0f, 1f) }
                .clip(RoundedCornerShape(sizes.corner))
                .clickable(onClickLabel = quayString(Res.string.connect_open)) { sheet.expand() }
                .barGestures { gestures.value }
                .testTag(BAR_TAG),
        ) {
            ConnectBar(
                host,
                playing,
                bar,
                look,
                sizes,
                stagger = stagger,
                shared = shared,
                hideShared = sheet.progress > 0f,
            )
        }
        if (bar.seek.fraction != null) {
            Box(
                Modifier.offset {
                    IntOffset(rect.left.roundToInt(), (rect.top - with(density) { BUBBLE_SPACE.toPx() }).roundToInt())
                }
                    .width(size.width),
            ) { SeekBubbleRow(playing, bar.seek, Modifier.width(size.width)) }
        }
    }
}

/**
 * Where the shared parts sit in the bar and in the sheet, relative to the overlay, so the cover and title can ride
 * from one to the other as the sheet opens.
 */
@Stable
internal class SharedBounds {
    enum class Part { BarCover, BarTitle, SheetCover, SheetTitle }

    private val bounds = mutableStateMapOf<Part, Rect>()

    /** The overlay's own position in the window. */
    var origin by mutableStateOf(Offset.Zero)

    operator fun get(part: Part): Rect? = bounds[part]?.translate(-origin)

    fun measure(part: Part): Modifier = Modifier.onGloballyPositioned { bounds[part] = it.boundsInRoot() }
}

/** The cover and title on their way between the bar and the sheet, at [progress]. */
@Composable
private fun SharedLayer(shared: SharedBounds, playing: RemotePlayback, look: ConnectLook, progress: Float) {
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize()) {
        val barCover = shared[SharedBounds.Part.BarCover]
        val sheetCover = shared[SharedBounds.Part.SheetCover]
        if (barCover != null && sheetCover != null) {
            val r = lerpRect(barCover, sheetCover, progress)
            val corner = lerp(BarSizes.Phone.coverCorner, SHEET_COVER_CORNER, progress)
            with(density) {
                ConnectCover(
                    look,
                    corner = corner,
                    modifier = Modifier.offset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                        .size(r.width.toDp(), r.height.toDp()),
                )
            }
        }
        val barTitle = shared[SharedBounds.Part.BarTitle]
        val sheetTitle = shared[SharedBounds.Part.SheetTitle]
        if (barTitle != null && sheetTitle != null) {
            val r = lerpRect(barTitle, sheetTitle, progress)
            val style = lerp(MaterialTheme.typography.titleSmall, MaterialTheme.typography.headlineSmall, progress)
            with(density) {
                Text(
                    playing.playback.title,
                    style = style,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.offset { IntOffset(r.left.roundToInt(), r.top.roundToInt()) }
                        .width(maxOf(r.width, sheetTitle.width).toDp()),
                )
            }
        }
    }
}

private fun lerpRect(a: Rect, b: Rect, t: Float) =
    Rect(lerp(a.left, b.left, t), lerp(a.top, b.top, t), lerp(a.right, b.right, t), lerp(a.bottom, b.bottom, t))

/** The drag that opens and closes the sheet: on the sheet itself, and from its scrolling content. */
internal class SheetDrag(val modifier: Modifier, val scroll: NestedScrollConnection)

@Composable
private fun rememberSheetDrag(sheet: ConnectSheetState, extent: Float): SheetDrag {
    val currentExtent by rememberUpdatedState(extent)
    val state = rememberDraggableState { delta -> sheet.drag(delta, currentExtent) }
    val scroll = remember(sheet) { SheetScrollConnection(sheet) { currentExtent } }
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
internal class SheetScrollConnection(private val sheet: ConnectSheetState, private val extent: () -> Float) :
    NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y >= 0f || !sheet.dragging) return Offset.Zero
        return Offset(0f, sheet.drag(available.y, extent(), overshoot = false))
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
        return Offset(0f, sheet.drag(available.y, extent()))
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
    val shared: SharedBounds,
) {
    @Composable
    fun Draw(modifier: Modifier = Modifier) {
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
                shared = shared,
                hideShared = sheet.progress < 1f,
            )
        }
    }
}

private fun Rect.size(density: Density) = with(density) { DpRect(width.toDp(), height.toDp()) }

internal data class DpRect(val width: Dp, val height: Dp)

/** A rounded rectangle at [rect] within the layer, drawn as the sheet's outline. */
private class RectShape(private val rect: Rect, private val corner: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        if (corner <= 0f) {
            Outline.Rectangle(rect)
        } else {
            Outline.Rounded(RoundRect(rect, CornerRadius(corner)))
        }
}

/** The bar's measurements: its height, its corner and the cover's height, whose corner follows from the inset. */
internal class BarSizes(val height: Dp, val corner: Dp, val cover: Dp) {
    /** The cover's inset from the bar's edge, the same on every side it is near. */
    val inset: Dp get() = (height - cover) / 2

    /** Concentric with the bar: its corner less the inset. */
    val coverCorner: Dp get() = (corner - inset).coerceAtLeast(4.dp)

    companion object {
        val Phone = BarSizes(height = 64.dp, corner = 20.dp, cover = 40.dp)
        val Wide = BarSizes(height = 72.dp, corner = 24.dp, cover = 48.dp)
    }
}

/** Where the phone's bar sits and where the sheet opens to, in pixels. */
internal data class ConnectGeometry(val bar: Rect, val sheet: Rect, val barCorner: Float, val sheetCorner: Float) {
    fun at(progress: Float) = lerpRect(bar, sheet, progress)

    companion object {
        fun phone(density: Density, width: Float, height: Float, barBottom: Dp) = with(density) {
            val margin = 8.dp.toPx()
            val barHeight = BarSizes.Phone.height.toPx()
            val bottom = height - barBottom.toPx() - margin
            ConnectGeometry(
                bar = Rect(margin, bottom - barHeight, width - margin, bottom),
                sheet = Rect(0f, 0f, width, height),
                barCorner = BarSizes.Phone.corner.toPx(),
                sheetCorner = 0f,
            )
        }
    }
}

internal const val BAR_TAG = "connect-bar"
private const val TICK_MS = 500L
private const val SCRIM_ALPHA = 0.4f
private const val BAR_FADE = 0.3f
private const val BAR_FADE_END = 0.4f
private const val MILLIS = 1_000.0

/** A change bigger than this (a seek, another title) settles on a spring rather than following frame by frame. */
private const val JUMP = 0.01f
private const val SETTLED = 0.0005f
private const val LIFT_SCALE = 0.025f
private val AXIS_LOCK = 8.dp
private val EDGE_WIDTH = 3.dp
private val FLING_AT = 500.dp
private val BOUNCE_LIMIT = 64.dp
private val WIDE_MARGIN = 16.dp
private val WIDE_BAR_WIDTH = 400.dp
private val BUBBLE_SPACE = 44.dp
internal val SHEET_COVER_CORNER = 20.dp
private val BOTTOM_END = TransformOrigin(1f, 1f)
