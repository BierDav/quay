package quay.ui.shared.connect

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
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
import androidx.compose.ui.unit.Velocity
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
import quay.api.generated.models.ConnectPlayback
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_collapse
import quay.ui.resources.connect_open
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.time.Instant
import kotlin.time.TimeSource

/** The open bar's pages: what plays, with its volume and where it plays, and the devices to pick from. */
internal enum class BarPage { MAIN, DEVICES }

/** The app's Quay Connect, with whether its bar is open, and on which of its pages. */
@Stable
class ConnectHost(val connect: QuayConnect) {
    /** Whether the bar has grown into its pages. */
    var expanded by mutableStateOf(false)
        private set

    /** The page the open bar shows while something plays; with nothing playing it shows the devices alone. */
    internal var page by mutableStateOf(BarPage.MAIN)

    /** Opens the bar on its first page; an open bar (a drag let go open, say) stays on the page it shows. */
    fun expand() {
        if (!expanded) page = BarPage.MAIN
        expanded = true
    }

    fun collapse() {
        expanded = false
    }

    /** A finger opening or closing the bar, while it holds it. */
    internal val drag = OpenDrag(this)

    /** A touchpad or wheel dragging the bar; the app takes its events while it runs ([connectTouchpad]). */
    internal val touchpad = TouchpadDrag()

    /**
     * Back (or Escape): gives up a drag where it started, or else goes back to the first page from the devices while
     * something plays ([paged]), or else closes the bar.
     */
    internal fun back(paged: Boolean = false) {
        when {
            drag.dragging -> drag.abort()
            paged && expanded && page == BarPage.DEVICES -> page = BarPage.MAIN
            else -> collapse()
        }
    }
}

/**
 * Quay Connect over the app: a bar with the device to watch on ([QuayConnect.selected]) whenever this device is
 * online. While that device plays, the bar shows it: the show's cover and colour, what plays, the device it plays on,
 * a fill that grows with playback (drag it sideways to seek) and play/pause. Otherwise it is a quiet device select
 * in Quay's own colours: "Watch on" and the device.
 *
 * A tap on the bar grows it in place into a list of every device, the bar's row staying on top as its header, and
 * below them, in a section of their own, whatever else this device can [cast] to; a tap on the header, outside it or
 * back folds it again. Dragged up or down, with a finger or a touchpad, it follows along ([OpenDrag]), giving way less
 * and less past open or closed, and so does a drag on the list past its top or end. The bar sits above the navigation
 * bar on a phone and at the bottom right on a wide window; [connectBarClearance] keeps pages clear of it.
 */
@Composable
fun ConnectOverlay(
    host: ConnectHost,
    store: ProfileSyncStore?,
    wide: Boolean,
    modifier: Modifier = Modifier,
    barBottom: Dp = 0.dp,
    cast: ConnectCastTargets? = null,
    onOpenTitle: ((titleId: String) -> Unit)? = null,
    cover: @Composable (playback: ConnectPlayback) -> Any? = { rememberConnectArtwork(store, it) },
) {
    val connect = host.connect
    val devices by connect.devices.collectAsStateWithLifecycle()
    val online by connect.online.collectAsStateWithLifecycle()
    val waitingForPlayback by connect.waitingForPlayback.collectAsStateWithLifecycle()
    val available = online && !waitingForPlayback
    val optimistic by connect.optimistic.collectAsStateWithLifecycle()
    val remembered by connect.remembered.collectAsStateWithLifecycle()
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(TICK_MS)
            tick++
        }
    }
    // Read so positions advance and optimistic commands show.
    val nowPlaying = remember(devices, optimistic, tick, available) { connect.nowPlaying() }
    val castingHere by connect.castingHere.collectAsStateWithLifecycle()
    val selected = remember(devices, optimistic, tick, remembered, castingHere, available) { connect.selected() }
    val local = remember(connect.identity) { connect.identity.asLocalDevice() }
    LaunchedEffect(available) { if (!available) host.collapse() }
    val seek = remember { SeekDrag() }
    val touchpad = host.touchpad
    AttachTouchpad(touchpad)
    ConnectBack(host, seek, paged = nowPlaying != null)

    val state = OverlayState(nowPlaying, selected ?: local, true)
    val playback = nowPlaying?.playback
    val look = rememberConnectLook(playback?.let { cover(it) }, playback?.let { it.titleId to it.episodeId })
    val fillState = rememberBarFill(nowPlaying, seek)
    // Read so a volume set here shows at once.
    connect.pendingVolumes.collectAsStateWithLifecycle().value
    val bar = BarState(devices, available, seek, selected?.id, touchpad, cast, onOpenTitle)
    cast?.let { CastWatch(connect, it) }
    ConnectPairingPrompt(connect, devices)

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
                ConnectLayers(host, state, bar, look, { fillState.value }, layout)
            }
        }
    }
}

/**
 * Back (Escape) on the bar: mid-seek it gives the seek up, the fill springing back to playback and the finger seeking
 * nothing more; otherwise [ConnectHost.back].
 */
@Composable
private fun ConnectBack(host: ConnectHost, seek: SeekDrag, paged: Boolean) {
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(
        back,
        isBackEnabled = host.expanded || host.drag.dragging || seek.fraction != null,
        onBackCompleted = { if (seek.fraction != null) seek.fraction = null else host.back(paged) },
    )
}

/**
 * Goes around both the app's pages and its [ConnectOverlay]: while a touchpad drags the bar, it takes the touchpad's
 * events wherever they land, as the bar moves out from under the cursor, and lets presses through.
 */
fun Modifier.connectTouchpad(host: ConnectHost?): Modifier = if (host == null) this else touchpadCapture(host.touchpad)

/**
 * What the overlay shows this frame: [device] to watch on, what it plays ([nowPlaying], null while idle), and whether
 * the bar shows at all; [device] also covers the one sliding away.
 */
internal class OverlayState(val nowPlaying: RemotePlayback?, val device: ConnectDevice?, val visible: Boolean)

/**
 * The devices the open bar lists with the [selected] one and what else it can [cast] to, the drag that seeks, the
 * touchpad's drag, and where a tap on the open bar's cover goes ([openTitle]).
 */
internal class BarState(
    val devices: List<ConnectDevice>,
    val online: Boolean,
    val seek: SeekDrag,
    val selected: String?,
    val touchpad: TouchpadDrag,
    val cast: ConnectCastTargets? = null,
    val openTitle: ((titleId: String) -> Unit)? = null,
)

/** How the bar is laid out: its [sizes], its [width] and the tallest it grows to, its list included. */
private class PanelLayout(val sizes: BarSizes, val width: Modifier, val maxHeight: Dp)

/** The bar, sliding in from below once this device is online and out when it goes offline. */
@Composable
private fun ConnectLayers(
    host: ConnectHost,
    state: OverlayState,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    layout: PanelLayout,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = state.visible,
        enter = slideInVertically(motion.defaultSpatialSpec()) { it * 2 } + fadeIn(motion.defaultEffectsSpec()),
        exit = slideOutVertically(motion.defaultSpatialSpec()) { it * 2 } + fadeOut(motion.fastEffectsSpec()),
    ) {
        state.device?.let { ConnectPanel(host, state.nowPlaying, it, bar, look, fill, layout) }
    }
}

/**
 * How much of a page's bottom the Connect bar covers, the bar's margins
 * included: pages add it to their bottom padding so their last row scrolls clear of it.
 */
fun connectBarClearance(host: ConnectHost?, wide: Boolean): Dp = when {
    host == null -> 0.dp
    wide -> BarSizes.Wide.height + WIDE_MARGIN * 2
    else -> BarSizes.Phone.height + PHONE_MARGIN * 2
}

private fun quay.api.connect.ConnectIdentity.asLocalDevice(): ConnectDevice {
    val epoch = Instant.fromEpochSeconds(0)
    return ConnectDevice(
        id = id,
        name = name,
        kind = kind,
        canPlay = canPlay,
        active = false,
        connectedAt = epoch,
        updatedAt = epoch,
    )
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
 * the devices unfolding below. Its corners stay the bar's. It lifts a little while a drag seeks, and slides down
 * under a drag down past closed.
 */
@Composable
private fun ConnectPanel(
    host: ConnectHost,
    playing: RemotePlayback?,
    device: ConnectDevice,
    bar: BarState,
    look: ConnectLook,
    fill: () -> Float,
    layout: PanelLayout,
) {
    val sizes = layout.sizes
    val motion = MaterialTheme.motionScheme
    val drag = host.drag
    val expansion = rememberExpansion(host)
    // Also below closed, so the list keeps its measure while the bar springs back up.
    val listShown by remember { derivedStateOf { host.expanded || drag.dragging || expansion.value != 0f } }
    val lift by animateFloatAsState(
        if (bar.seek.fraction != null) 1f else 0f,
        motion.defaultSpatialSpec(),
        label = "lift",
    )
    val fling = with(LocalDensity.current) { OPEN_FLING.toPx() }
    val gestures = rememberSeekGestures(host.connect, playing, bar.seek, fill, drag, fling)
    val stagger = rememberStagger(Unit)
    Column(layout.width) {
        SeekBubbleRow(playing?.durationSeconds ?: 0.0, bar.seek, Modifier.fillMaxWidth())
        GrowingColumn(
            expansion = { expansion.value },
            listMax = layout.maxHeight - sizes.height,
            drag = drag,
            modifier = Modifier.fillMaxWidth()
                .graphicsLayer {
                    val open = expansion.value.coerceIn(0f, 1f)
                    val scale = 1f + LIFT_SCALE * lift
                    transformOrigin = BOTTOM_CENTER
                    scaleX = scale
                    scaleY = scale
                    // Below closed (a drag down, or the spring's overshoot): it slides down after the finger.
                    translationY = (-expansion.value).coerceAtLeast(0f) * drag.range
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
                        enabled = bar.online,
                        interactionSource = null,
                        indication = ripple(color = Color.Black),
                        onClickLabel = label,
                    ) { if (host.expanded) host.collapse() else host.expand() }
                    .then(
                        if (bar.online) {
                            Modifier.barGestures { gestures.value }
                                .barScrolls(bar.touchpad) { gestures.value }
                        } else {
                            Modifier
                        },
                    )
                    .testTag(BAR_TAG),
            ) {
                val openTitle = bar.openTitle
                ConnectBar(
                    host.connect,
                    playing,
                    device,
                    bar,
                    look,
                    sizes,
                    stagger = stagger,
                    expanded = host.expanded,
                    onOpenTitle = if (openTitle != null && playing != null) {
                        {
                            host.collapse()
                            openTitle(playing.playback.titleId)
                        }
                    } else {
                        null
                    },
                )
            }
            if (listShown) BarPages(host, playing, bar, look, fling) { expansion.value }
        }
    }
}

/**
 * How open the bar is: 0 folded, 1 open, a touch past 1 as the spring overshoots. It springs to [ConnectHost.expanded]
 * on the theme's spatial spring, carrying on at the speed a drag let go with, and follows the finger while one holds
 * it. Let go past open or closed, it settles back without overshooting, as iOS does.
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
                val release = host.drag.takeRelease()
                expansion.animateTo(if (open) 1f else 0f, if (release.back) BOUNCE_BACK else spec, release.velocity)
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
        drag.measured(list?.height ?: 0, header.height + listMax.toPx())
        layout(width, header.height + grown) {
            list?.place(0, header.height)
            header.place(0, 0)
        }
    }
}

/**
 * The open bar's pages on the bar's own fill, fading in as it grows. While something plays it opens on [BarMainPage]:
 * the volume of the device it plays on, and that device, whose row leads to the devices; with nothing playing it
 * shows the devices alone. The devices are [ConnectPickList], which the player's Connect card shows too: the selected
 * device on the show's lighter tint with its check in the accent, and under them, the same way, the receivers this
 * device can cast to, itself or through another device. Picking one selects it (moving playback there, if any) and
 * folds the bar; while this device casts to it, this device is the one to watch on ([QuayConnect.castingHere]). The
 * pages slide sideways into each other, forwards to the devices and back. A drag on a page past its top or end moves
 * the bar instead ([ListOverscroll], [listScrolls]).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BarPages(
    host: ConnectHost,
    playing: RemotePlayback?,
    bar: BarState,
    look: ConnectLook,
    fling: Float,
    expansion: () -> Float,
) {
    val overscroll = remember(host, fling) { ListOverscroll(host.drag, fling) }
    val scroll = rememberScrollState()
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
    // The playback it last showed, so the first page keeps its volume while the bar folds after playback stopped.
    val shown = remember { mutableStateOf<RemotePlayback?>(null) }
    SideEffect { if (playing != null) shown.value = playing }
    val page = if (playing == null) BarPage.DEVICES else host.page
    val motion = MaterialTheme.motionScheme
    Column(
        Modifier.fillMaxWidth()
            .graphicsLayer { alpha = ((expansion() - LIST_FADE_FROM) / LIST_FADE).coerceIn(0f, 1f) }
            .listScrolls(bar.touchpad, scroll) { listGestures(host.drag, fling) }
            .nestedScroll(overscroll)
            .verticalScroll(scroll)
            .padding(horizontal = 4.dp)
            .padding(top = 4.dp, bottom = 8.dp)
            .testTag(DEVICES_TAG),
    ) {
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                val forward = targetState.ordinal > initialState.ordinal
                (
                    slideInHorizontally(motion.defaultSpatialSpec()) { if (forward) it else -it } +
                        fadeIn(motion.defaultEffectsSpec())
                    )
                    .togetherWith(
                        slideOutHorizontally(motion.defaultSpatialSpec()) { if (forward) -it / 3 else it / 3 } +
                            fadeOut(motion.fastEffectsSpec()),
                    )
                    .using(SizeTransform(clip = true))
            },
            label = "bar-page",
        ) { target ->
            when (target) {
                BarPage.MAIN -> {
                    val main = playing ?: shown.value
                    if (main != null) {
                        BarMainPage(host.connect, main, bar, look, onDevices = { host.page = BarPage.DEVICES })
                    }
                }

                BarPage.DEVICES -> Column(Modifier.fillMaxWidth()) {
                    if (playing != null) BarPageHeader(look) { host.page = BarPage.MAIN }
                    ConnectPickList(
                        host.connect,
                        bar.devices,
                        bar.online,
                        bar.selected,
                        bar.cast,
                        onPick = host::collapse,
                        Modifier.fillMaxWidth(),
                        colors = colors,
                    )
                }
            }
        }
    }
}

/**
 * Opening and closing the bar with a drag up or down on it. While the finger holds it, [held] is how open it is (0
 * closed, 1 open), following the finger one to one over the height the list grows by; past open or closed it gives
 * way less and less without ever stopping, as iOS's rubber band does (below 0 the bar slides down, above 1 it
 * stretches). Let go, it springs open or closed by where it stands, or by the way it was flung, carrying on at the
 * speed it was let go with; let go past open or closed, it goes straight back rather than on with the flick. Back
 * (Escape) while it drags gives the drag up: the bar springs back to how it was.
 */
@Stable
internal class OpenDrag(private val host: ConnectHost) {
    /** How open the bar is while a finger holds it; null while none does, or once it gave the drag up. */
    var held by mutableStateOf<Float?>(null)
        private set

    val dragging: Boolean get() = held != null

    /** The height the list grows the container by, as it last measured, in pixels. */
    var range = 0f
        private set

    /** The rubber band's dimension: the tallest the bar grows, in pixels. */
    private var dimension = 0f
    private var from = 0f
    private var pulled = 0f

    /** How a release left the bar, for its spring to carry on from. */
    private var release = Release.Still

    fun measured(range: Int, dimension: Float) {
        val first = this.range == 0f && range > 0
        this.range = range.toFloat()
        this.dimension = dimension
        // A drag that moved before the list measured (a touchpad's first events often do) catches up now.
        if (first && held != null) held = rubberBand(from - pulled / this.range)
    }

    fun start() {
        from = if (host.expanded) 1f else 0f
        pulled = 0f
        release = Release.Still
        held = from
    }

    /** The finger moved [dy] down; before the list has measured, it catches up once it has. */
    fun move(dy: Float) {
        if (held == null) return
        pulled += dy
        held = if (range > 0f) rubberBand(from - pulled / range) else from
    }

    /** [open] where the finger would take it; past 0 or 1, the farther it goes the less it gives, never stopping. */
    private fun rubberBand(open: Float): Float {
        val edge = open.coerceIn(0f, 1f)
        val over = abs(open - edge) * range
        if (over == 0f || dimension <= 0f) return edge
        val given = over * RUBBER_BAND * dimension / (over * RUBBER_BAND + dimension)
        return edge + (if (open > edge) given else -given) / range
    }

    /** Let go at [velocity] pixels per second down: open past halfway or flung up faster than [fling]. */
    fun end(velocity: Float, fling: Float) {
        val at = held ?: return
        val open = when {
            velocity < -fling -> true
            velocity > fling -> false
            else -> at > HALF
        }
        release = released(at, from - pulled / range, if (range > 0f) -velocity / range else 0f)
        held = null
        // This device may have gone offline under the finger, taking the bar with it; there is nothing to open then.
        if (open && host.connect.online.value) host.expand() else host.collapse()
    }

    /**
     * Let go at [at] (the finger at [pull]) moving at [speed] openness per second. Past open or closed the bar moves
     * only as much as the band gives the finger there, so it keeps that share of the speed, and none at all of a
     * flick farther out: it goes straight back, never so fast that it overshoots the end.
     */
    private fun released(at: Float, pull: Float, speed: Float): Release {
        val edge = at.coerceIn(0f, 1f)
        if (at == edge) return Release(speed, back = false)
        val outward = (at > edge) == (speed > 0f)
        if (outward || dimension <= 0f) return Release(0f, back = true)
        val over = abs(pull - edge) * range
        val give = RUBBER_BAND * dimension * dimension / ((over * RUBBER_BAND + dimension).let { it * it })
        // A critically damped spring overshoots only when it starts faster than its angular frequency times the gap.
        val most = sqrt(BOUNCE_STIFFNESS) * abs(at - edge)
        return Release((speed * give).coerceIn(-most, most), back = true)
    }

    /** Gives the drag up: the bar springs back to how it was before, and the finger moves nothing more. */
    fun abort() {
        release = Release.Still
        held = null
    }

    fun takeRelease(): Release = release.also { release = Release.Still }

    /** The [velocity] a release left the bar with, in openness per second, and whether it was let go past an end. */
    class Release(val velocity: Float, val back: Boolean) {
        companion object {
            val Still = Release(0f, back = false)
        }
    }
}

/**
 * Hands the open list's drags past its ends to [drag]: on from its top down, the bar follows the finger towards
 * closed, and up past its end, it stretches. Once a drag goes to the bar it stays there until the finger lifts,
 * when it settles by position and speed just as a drag on the header does. A touchpad's go by [listScrolls].
 */
private class ListOverscroll(private val drag: OpenDrag, private val fling: Float) : NestedScrollConnection {
    private var driving = false

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (!driving || source != NestedScrollSource.UserInput) return Offset.Zero
        drag.move(available.y)
        return Offset(0f, available.y)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (driving || source != NestedScrollSource.UserInput || available.y == 0f) return Offset.Zero
        driving = true
        drag.start()
        drag.move(available.y)
        return Offset(0f, available.y)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!driving) return Velocity.Zero
        driving = false
        drag.end(available.y, fling)
        return available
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
    /** A vertical drag whose handler went away; without it, the drag ends as if let go still. */
    val onVerticalCancel: (() -> Unit)? = null,
)

/**
 * The bar's drags, locked to the axis of their first [AXIS_LOCK] of movement so they never fight: sideways seeks,
 * up and down opens and closes the bar. A seek whose finger leaves the bar is given up, the fill springing back to
 * playback, so sliding off is the way to change one's mind. Once a drag picks its axis it takes
 * the pointer, so the bar's buttons under the finger don't also fire; a tap without a drag still reaches them.
 */
internal fun Modifier.barGestures(gestures: () -> BarGestures): Modifier = pointerInput(Unit) {
    val lock = AXIS_LOCK.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val drag = AxisDrag(gestures(), lock, size.width.toFloat(), size.height.toFloat())
        drag.start(down)
        var finished = false
        try {
            var going = true
            while (going) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                going = change != null && change.pressed && drag.move(change)
                if (change != null && !change.pressed) drag.release(change)
            }
            finished = true
        } finally {
            // Also when the handler goes away mid-drag, so a drag is always ended once.
            drag.end(cancelled = !finished)
        }
    }
}

/** One drag on the bar: it gathers movement until [lock], then picks its axis and keeps to it. */
internal class AxisDrag(
    private val gestures: BarGestures,
    private val lock: Float,
    private val width: Float,
    private val height: Float,
) {
    private val tracker = VelocityTracker()
    private var moved = Offset.Zero
    private var axis: Orientation? = null

    /** Set once the drag turned out not to be the bar's: vertical where only seeking is wanted. */
    private var abandoned = false

    /** Set once a seek left the bar and was given up. */
    private var left = false

    // The down itself, so the tracker starts from where the finger is: it adds up the moves after it from there,
    // which keeps the speed right while the bar moves under the finger.
    fun start(down: PointerInputChange) = tracker.addPointerInputChange(down)

    /** Takes [change]; false once the drag is not the bar's (someone else consumed it, or it went the other way). */
    fun move(change: PointerInputChange): Boolean {
        if (axis == null && change.isConsumed) return false
        tracker.addPointerInputChange(change)
        if (step(change.positionChange())) change.consume()
        leaveIfOff(change.position)
        return !abandoned && !left
    }

    private var scrolled = Offset.Zero

    /** Takes a touchpad or wheel's [delta] at [uptime]; false once the drag is not the bar's. */
    fun scroll(delta: Offset, uptime: Long): Boolean {
        if (scrolled == Offset.Zero) tracker.addPosition(uptime - 1, scrolled)
        scrolled += delta
        tracker.addPosition(uptime, scrolled)
        step(delta)
        return !abandoned
    }

    /** Moves the bar by [delta] along the drag's axis, once it has one; true if it did. */
    private fun step(delta: Offset): Boolean {
        val step = (if (axis == null) pick(delta) else along(delta)) ?: return false
        if (axis == Orientation.Horizontal) gestures.onSeek(step / width) else gestures.onVertical?.invoke(step)
        return true
    }

    /** The finger lifted at [change]: a seek let go off the bar is given up, like one that slid off it. */
    fun release(change: PointerInputChange) = leaveIfOff(change.position)

    private fun leaveIfOff(position: Offset) {
        val off = position.x !in 0f..width || position.y !in 0f..height
        if (axis == Orientation.Horizontal && !left && off) {
            left = true
            gestures.onSeekCancel()
        }
    }

    /** Past the lock: the axis most of the movement so far took, and all of that movement along it. */
    private fun pick(delta: Offset): Float? {
        moved += delta
        if (moved == Offset.Zero || moved.getDistance() < lock) return null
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
            Orientation.Horizontal -> if (left) {
                Unit
            } else if (cancelled) {
                gestures.onSeekCancel()
            } else {
                gestures.onSeekEnd()
            }

            Orientation.Vertical -> {
                val cancel = gestures.onVerticalCancel
                if (cancelled &&
                    cancel != null
                ) {
                    cancel()
                } else {
                    gestures.onVerticalEnd?.invoke(if (cancelled) 0f else tracker.calculateVelocity().y)
                }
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
        // Nothing plays: the fill drains away.
        fill.animateTo(0f, spec)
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
private fun SeekBubbleRow(durationSeconds: Double, seek: SeekDrag, modifier: Modifier = Modifier) {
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
                SeekBubble(formatPlaybackTime(last * durationSeconds))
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
private val BOTTOM_CENTER = TransformOrigin(0.5f, 1f)

/** How much of the finger's way a drag past open or closed gives at first: iOS's rubber band constant. */
private const val RUBBER_BAND = 0.55f

/** Let go past open or closed, the bar goes back critically damped, as iOS's scroll views do. */
private const val BOUNCE_STIFFNESS = Spring.StiffnessMediumLow
private val BOUNCE_BACK = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = BOUNCE_STIFFNESS)
