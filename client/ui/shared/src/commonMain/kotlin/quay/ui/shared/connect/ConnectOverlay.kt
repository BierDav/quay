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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.api.generated.models.ConnectDevice
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_collapse
import quay.ui.resources.connect_open
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** The app's Quay Connect, with whether its bar is open into the device list and the wide window's device menu. */
@Stable
class ConnectHost(val connect: QuayConnect) {
    /** Whether the bar has grown into the list of devices. */
    var expanded by mutableStateOf(false)
        private set

    /** Whether the wide window's own device menu is open, while nothing plays elsewhere. */
    var menuOpen by mutableStateOf(false)

    fun expand() {
        expanded = true
    }

    fun collapse() {
        expanded = false
    }

    /** A finger opening or closing the bar, while it holds it. */
    internal val drag = OpenDrag(this)

    /** Back (or Escape): gives up a drag where it started, or else closes the bar. */
    internal fun back() {
        if (drag.dragging) drag.abort() else collapse()
    }
}

/**
 * Quay Connect over the app. While another device plays, a bar shows it: the show's cover and colour, what plays,
 * the device it plays on, a fill that grows with playback (drag it sideways to seek) and play/pause.
 *
 * A tap on the bar grows it in place into a list of every device, the bar's row staying on top as its header; a tap
 * on the header, outside it or back folds it again. Dragged up or down, it follows the finger ([OpenDrag]). The bar
 * sits above the navigation bar on a phone and at the bottom right on a wide window, where with nothing playing
 * elsewhere a device menu stands there alone once other devices are online.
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
    // Read so positions advance and optimistic commands show.
    val nowPlaying = remember(devices, optimistic, tick) { connect.nowPlaying() }
    // What left keeps showing while it slides away.
    val last = remember { mutableStateOf<RemotePlayback?>(null) }
    SideEffect { if (nowPlaying != null) last.value = nowPlaying }
    val playingElsewhere = nowPlaying != null
    // The bar takes the open list with it when it leaves; the wide window's lone menu gives way when it arrives.
    LaunchedEffect(playingElsewhere) { if (playingElsewhere) host.menuOpen = false else host.collapse() }
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = host.expanded || host.drag.dragging, onBackCompleted = host::back)

    val others = devices.count { it.canPlay && it.id != connect.identity.id }
    val state = OverlayState(
        nowPlaying,
        nowPlaying ?: last.value,
        devices,
        online,
        showChip =
        others > 0 || host.menuOpen,
    )
    val look = rememberConnectLook(state.shown?.let { cover(it.playback.videoId) })
    val seek = remember { SeekDrag() }
    val fillState = rememberBarFill(state.shown, seek)
    val bar = BarState(devices, online, seek)

    // The layers paint their own fill rather than sitting in a Surface, so they set the matching content color.
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        BoxWithConstraints(modifier.fillMaxSize()) {
            if (host.expanded) OutsideTaps(host::collapse)
            val layout = PanelLayout(
                sizes = if (wide) BarSizes.Wide else BarSizes.Phone,
                width = if (wide) Modifier.width(WIDE_BAR_WIDTH) else Modifier.fillMaxWidth(),
                maxHeight = maxHeight * MAX_HEIGHT_SHARE,
            )
            Box(
                Modifier.fillMaxSize().then(
                    if (wide) {
                        Modifier.padding(WIDE_MARGIN)
                    } else {
                        Modifier.padding(start = PHONE_MARGIN, end = PHONE_MARGIN, bottom = barBottom + PHONE_MARGIN)
                    },
                ),
                contentAlignment = if (wide) Alignment.BottomEnd else Alignment.BottomCenter,
            ) {
                ConnectLayers(host, state, bar, look, { fillState.value }, layout, wide)
            }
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

/** The devices the open bar lists, and the drag that seeks. */
internal class BarState(val devices: List<ConnectDevice>, val online: Boolean, val seek: SeekDrag)

/** How the bar is laid out: its [sizes], its [width] and the tallest it grows to, its list included. */
private class PanelLayout(val sizes: BarSizes, val width: Modifier, val maxHeight: Dp)

/** The bar while something plays elsewhere; on a wide window, the device menu on its own otherwise. */
@Composable
private fun ConnectLayers(
    host: ConnectHost,
    state: OverlayState,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    layout: PanelLayout,
    wide: Boolean,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = state.nowPlaying != null,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it * 2 } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.defaultSpatialSpec()) { it * 2 } + fadeOut(motion.fastEffectsSpec()),
    ) {
        state.shown?.let { ConnectPanel(host, it, bar, look, fill, layout) }
    }
    if (!wide) return
    AnimatedVisibility(
        visible = state.nowPlaying == null && state.showChip,
        enter = scaleIn(motion.defaultSpatialSpec(), initialScale = 0.6f, transformOrigin = BOTTOM_END) +
            fadeIn(motion.defaultEffectsSpec()),
        exit = scaleOut(motion.fastSpatialSpec(), targetScale = 0.6f, transformOrigin = BOTTOM_END) +
            fadeOut(motion.fastEffectsSpec()),
    ) {
        val label =
            state.devices.firstOrNull { it.active } ?: state.devices.firstOrNull { it.id == host.connect.identity.id }
        DeviceChip(host, bar, label = label)
    }
}

/** While the bar is open: catches a tap beside it, which folds it. It draws nothing; this is no full-screen mode. */
@Composable
private fun OutsideTaps(onTap: () -> Unit) {
    Box(
        Modifier.fillMaxSize()
            // The header's own click speaks for it; this only catches taps beside the bar.
            .clickable(interactionSource = null, indication = null, onClick = onTap)
            .clearAndSetSemantics {},
    )
}

/**
 * The bar, and the container it grows into: one shape that rises from the bottom on the theme's spatial spring (or
 * with the finger, while one drags it), its shadow deepening as it opens, the bar's row riding up as its header and
 * the devices unfolding below. Its corners stay the bar's. It lifts a little while a drag seeks.
 */
@Composable
private fun ConnectPanel(
    host: ConnectHost,
    playing: RemotePlayback,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    layout: PanelLayout,
) {
    val sizes = layout.sizes
    val motion = MaterialTheme.motionScheme
    val drag = host.drag
    val expansion = rememberExpansion(host)
    val listShown by remember { derivedStateOf { host.expanded || drag.dragging || expansion.value > 0f } }
    val lift by animateFloatAsState(
        if (bar.seek.fraction != null) 1f else 0f,
        motion.defaultSpatialSpec(),
        label = "lift",
    )
    val fling = with(LocalDensity.current) { OPEN_FLING.toPx() }
    val gestures = rememberSeekGestures(host.connect, playing, bar.seek, fill, drag, fling)
    val stagger = rememberStagger(Unit)
    Column(layout.width) {
        SeekBubbleRow(playing, bar.seek, Modifier.fillMaxWidth())
        GrowingColumn(
            expansion = { expansion.value },
            listMax = layout.maxHeight - sizes.height,
            drag = drag,
            modifier = Modifier.fillMaxWidth()
                .graphicsLayer {
                    val open = expansion.value.coerceIn(0f, 1f)
                    val scale = 1f + LIFT_SCALE * lift
                    scaleX = scale
                    scaleY = scale
                    shadowElevation = (2f + 6f * lift + OPEN_ELEVATION * open) * density
                    shape = RoundedCornerShape(sizes.corner)
                    clip = true
                }
                .background(look.tint.container),
        ) {
            val label = quayString(if (host.expanded) Res.string.connect_collapse else Res.string.connect_open)
            Box(
                Modifier.fillMaxWidth().height(sizes.height)
                    .drawBehind { drawBarFill(look, fill(), lift, Rect(Offset.Zero, size)) }
                    // A dark state layer: it deepens the fill rather than lightening it, so the light text and the
                    // accent device line keep their contrast while hovered or pressed.
                    .clickable(
                        interactionSource = null,
                        indication = ripple(color = Color.Black),
                        onClickLabel = label,
                    ) { if (host.expanded) host.collapse() else host.expand() }
                    .barGestures { gestures.value }
                    .testTag(BAR_TAG),
            ) {
                ConnectBar(host.connect, playing, bar, look, sizes, stagger = stagger, expanded = host.expanded)
            }
            if (listShown) BarDevices(host, bar, look) { expansion.value }
        }
    }
}

/**
 * How open the bar is: 0 folded, 1 open, a touch past 1 as the spring overshoots. It springs to [ConnectHost.expanded]
 * on the theme's spatial spring, carrying on at the speed a drag let go with, and follows the finger while one holds
 * it.
 */
@Composable
private fun rememberExpansion(host: ConnectHost): State<Float> {
    val expansion = remember { Animatable(if (host.expanded) 1f else 0f) }
    val spec by rememberUpdatedState(MaterialTheme.motionScheme.defaultSpatialSpec<Float>())
    LaunchedEffect(host) {
        snapshotFlow { host.drag.held to host.expanded }.collectLatest { (held, open) ->
            if (held != null) {
                expansion.snapTo(held)
            } else {
                expansion.animateTo(if (open) 1f else 0f, spec, host.drag.takeVelocity())
            }
        }
    }
    return expansion.asState()
}

/**
 * The header and, under it, the list, the list's height scaled by [expansion] (0 folded, 1 open, a touch past 1
 * as the spring overshoots) so the container grows with it. The list is never taller than [listMax]; past that it
 * scrolls. It tells [drag] how it measured, for the finger to move it.
 */
@Composable
private fun GrowingColumn(
    expansion: () -> Float,
    listMax: Dp,
    drag: OpenDrag,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content, modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val header = measurables[0].measure(Constraints.fixedWidth(width))
        val list = measurables.getOrNull(1)?.measure(
            Constraints(minWidth = width, maxWidth = width, maxHeight = listMax.roundToPx().coerceAtLeast(0)),
        )
        val grown = ((list?.height ?: 0) * expansion().coerceAtLeast(0f)).roundToInt()
        drag.measured(header.height, list?.height ?: 0, header.height + grown)
        layout(width, header.height + grown) {
            list?.place(0, header.height)
            header.place(0, 0)
        }
    }
}

/**
 * The open bar's devices on the bar's own fill, the active one on the show's lighter tint with its check in the
 * accent. They fade in as it grows; picking one moves playback there and folds the bar.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BarDevices(host: ConnectHost, bar: BarState, look: ConnectLook, expansion: () -> Float) {
    val ink = MaterialTheme.colorScheme.onSurface
    val colors = MenuDefaults.selectableItemColors(
        containerColor = Color.Transparent,
        textColor = ink,
        leadingIconColor = ink,
        trailingContentColor = look.tint.accent,
        selectedContainerColor = look.tint.progress,
        selectedTextColor = ink,
        selectedLeadingIconColor = ink,
        selectedTrailingContentColor = look.tint.accent,
    )
    Column(
        Modifier.fillMaxWidth()
            .graphicsLayer { alpha = ((expansion() - LIST_FADE_FROM) / LIST_FADE).coerceIn(0f, 1f) }
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 4.dp)
            .padding(top = 4.dp, bottom = 8.dp)
            .testTag(DEVICES_TAG),
    ) {
        ConnectDeviceMenu(
            host.connect,
            bar.devices,
            bar.online,
            onPick = { host.collapse() },
            Modifier.fillMaxWidth(),
            colors = colors,
        )
    }
}

/**
 * Opening and closing the bar with a drag up or down on it. While the finger holds it, [held] is how open it is (0
 * closed, 1 open), following the finger one to one over the height the list grows by; let go, it settles open or
 * closed by where it stands, or by the way it was flung. A finger that leaves the container, or back (Escape) while
 * it drags, gives the drag up: the bar springs back to how it was.
 */
@Stable
internal class OpenDrag(private val host: ConnectHost) {
    /** How open the bar is while a finger holds it; null while none does, or once it gave the drag up. */
    var held by mutableStateOf<Float?>(null)
        private set

    val dragging: Boolean get() = held != null

    /** As the container last measured, in pixels: its header, the height its list grows by, and its own height. */
    private var header = 0f
    private var range = 0f
    private var laidOut = 0f
    private var from = 0f
    private var pulled = 0f

    /** The speed a release left the bar with, in openness per second, for its spring to carry on from. */
    private var velocity = 0f

    fun measured(header: Int, range: Int, height: Int) {
        this.header = header.toFloat()
        this.range = range.toFloat()
        laidOut = height.toFloat()
    }

    fun start() {
        from = if (host.expanded) 1f else 0f
        pulled = 0f
        velocity = 0f
        held = from
    }

    /** The finger moved [dy] down; before the list has measured, it catches up once it has. */
    fun move(dy: Float) {
        if (held == null) return
        pulled += dy
        held = if (range > 0f) (from - pulled / range).coerceIn(0f, 1f) else from
    }

    /** Let go at [velocity] pixels per second down: open past halfway or flung up faster than [fling]. */
    fun end(velocity: Float, fling: Float) {
        val at = held ?: return
        val open = when {
            velocity < -fling -> true
            velocity > fling -> false
            else -> at > HALF
        }
        this.velocity = if (range > 0f) -velocity / range else 0f
        held = null
        // Playback elsewhere may have ended under the finger; there is nothing to open then.
        if (open && host.connect.nowPlaying() != null) host.expand() else host.collapse()
    }

    /** Gives the drag up: the bar springs back to how it was before, and the finger moves nothing more. */
    fun abort() {
        velocity = 0f
        held = null
    }

    fun takeVelocity(): Float = velocity.also { velocity = 0f }

    /**
     * Whether [position], local to the header (which sits at the top of the container), is on the container now.
     * The container's bottom stays put while its top follows the finger, so the finger is measured from the bottom.
     * A finger that runs on past the top of the fully open container, or below the closed bar, still pulls the way
     * it went; only one that turns off it gives the drag up.
     */
    fun covers(position: Offset, width: Float): Boolean {
        val open = held ?: return true
        val above = laidOut - position.y
        val height = if (range > 0f) header + open * range else Float.POSITIVE_INFINITY
        val onward = (above > height && open >= 1f) || (above < 0f && open <= 0f)
        return position.x in 0f..width && (above in 0f..height || onward)
    }
}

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

/** The bar's actions on a drag: seeking sideways, and opening or closing it up and down. */
internal class BarGestures(
    val onSeekStart: () -> Unit,
    val onSeek: (fractionDelta: Float) -> Unit,
    val onSeekEnd: () -> Unit,
    val onSeekCancel: () -> Unit = {},
    val onVertical: ((delta: Float) -> Unit)? = null,
    val onVerticalEnd: ((velocity: Float) -> Unit)? = null,
    val onVerticalStart: () -> Unit = {},
    /** Gives a vertical drag up, once the finger left the container. */
    val onVerticalCancel: () -> Unit = {},
    /** Whether a point, local to the bar, is still on what a vertical drag moves; leaving it cancels the drag. */
    val covers: (position: Offset, width: Float) -> Boolean = { _, _ -> true },
)

/**
 * The bar's drags, locked to the axis of their first [AXIS_LOCK] of movement so they never fight: sideways seeks,
 * up and down opens and closes the bar, until the finger leaves what it moves. Once a drag picks its axis it takes
 * the pointer, so the bar's buttons under the finger don't also fire; a tap without a drag still reaches them.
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
            // Also when the handler goes away mid-drag, so a drag is always ended once.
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

    /** Set once a vertical drag left the container and was given up. */
    private var left = false

    // The down itself, so the tracker starts from where the finger is: it adds up the moves after it from there,
    // which keeps the speed right while the bar moves under the finger.
    fun start(down: PointerInputChange) = tracker.addPointerInputChange(down)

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
        if (axis == Orientation.Vertical && !gestures.covers(change.position, width)) {
            left = true
            gestures.onVerticalCancel()
        }
        return !abandoned && !left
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
        if (horizontal) gestures.onSeekStart() else gestures.onVerticalStart()
        return along(moved)
    }

    private fun along(offset: Offset) = if (axis == Orientation.Horizontal) offset.x else offset.y

    fun end(cancelled: Boolean) {
        when (axis) {
            Orientation.Horizontal -> if (cancelled) gestures.onSeekCancel() else gestures.onSeekEnd()

            Orientation.Vertical -> if (!left) {
                gestures.onVerticalEnd?.invoke(if (cancelled) 0f else tracker.calculateVelocity().y)
            }

            null -> Unit
        }
    }
}

/**
 * Seeking on the bar: the fill follows the finger and, let go, [QuayConnect.seek] goes to the device. Up and down it
 * [open]s or closes the bar, a release faster than [fling] pixels per second deciding which.
 */
@Composable
private fun rememberSeekGestures(
    connect: QuayConnect,
    playing: RemotePlayback?,
    seek: SeekDrag,
    fill: () -> Float,
    open: OpenDrag,
    fling: Float,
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
            onVertical = open::move,
            onVerticalEnd = { open.end(it, fling) },
            onVerticalStart = open::start,
            onVerticalCancel = open::abort,
            covers = open::covers,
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

internal const val BAR_TAG = "connect-bar"
internal const val DEVICES_TAG = "connect-devices"
private const val TICK_MS = 500L
private const val MILLIS = 1_000.0

/** A change bigger than this (a seek, another title) settles on a spring rather than following frame by frame. */
private const val JUMP = 0.01f
private const val SETTLED = 0.0005f
private const val LIFT_SCALE = 0.025f

/** The most of the window the open bar takes, its list included. */
private const val MAX_HEIGHT_SHARE = 0.6f

/** The open list fades in over this much of the opening, from [LIST_FADE_FROM]. */
private const val LIST_FADE_FROM = 0.15f
private const val LIST_FADE = 0.5f
private const val OPEN_ELEVATION = 4f
private const val HALF = 0.5f
private val OPEN_FLING = 500.dp
private val AXIS_LOCK = 8.dp
private val EDGE_WIDTH = 3.dp
private val PHONE_MARGIN = 8.dp
private val WIDE_MARGIN = 16.dp
private val WIDE_BAR_WIDTH = 400.dp
private val BOTTOM_END = TransformOrigin(1f, 1f)
