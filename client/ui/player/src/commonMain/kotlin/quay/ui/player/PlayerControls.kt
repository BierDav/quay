package quay.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import kotlinx.coroutines.delay
import quay.data.video.VideoThumbnails
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_pause
import quay.ui.resources.connect_play
import quay.ui.resources.player_muted
import quay.ui.resources.player_seek
import quay.ui.resources.player_seek_seconds
import quay.ui.resources.player_volume
import quay.ui.shared.tv.tvShowsOwnFocus
import kotlin.math.abs
import kotlin.math.roundToInt

/** The player's dark glass for cards and cues, and the color of its icons and text. */
val playerShade = Color(0xD9232323)
val playerInk = Color(0xFFF7F7F7)
internal val playerControlBackground = Color(0x80202020)

internal sealed interface PlayerCue {
    data class Seek(val millis: Long, val at: Long) : PlayerCue
    data class Volume(val level: Float, val at: Long) : PlayerCue
    data class Zoom(val mode: VideoZoom, val at: Long) : PlayerCue
}

@Suppress("CompositionLocalAllowlist") // Every overlay samples the same player surface.
internal val LocalPlayerBackdrop = staticCompositionLocalOf<HazeState?> { null }

/** The player's glass in [shape]: the video blurred behind it where the platform affords that, tinted [tint]. */
@Composable
fun Modifier.playerBackdrop(shape: Shape, tint: Color = playerControlBackground): Modifier {
    val source = LocalPlayerBackdrop.current
    val clipped = clip(shape)
    if (source == null) return clipped.background(tint)
    val style = remember(tint) {
        HazeBlurStyle {
            val overlay = HazeColorEffect.tint(tint)
            blurRadius(22.dp)
            noiseFactor(0f)
            backgroundColor(Color.Black)
            colorEffects(listOf(overlay))
            fallbackColorEffect(overlay)
        }
    }
    return clipped.hazeBlur(input = HazeInput.Sources(source), style = style)
}

/** The round play button's diameter. */
internal val PlayPauseSize = 84.dp

/** The ink on a glass control's focus fill. */
internal val playerFocusedInk = Color(0xFF151515)

/**
 * How far the glass control [source] belongs to shows focus (a keyboard's or a TV remote's), from 0 to 1: its
 * container fills with the ink and its content turns dark ([inkOver]), on every platform alike. On a TV the remote's
 * ring stays off it ([tvShowsOwnFocus]).
 */
@Composable
internal fun focusFill(source: InteractionSource): Float {
    val focused by source.collectIsFocusedAsState()
    val fill by animateFloatAsState(
        if (focused) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "focus-fill",
    )
    return fill
}

/** The content's ink on a control filled [fill] of the way for focus. */
internal fun inkOver(fill: Float): Color = lerp(playerInk, playerFocusedInk, fill)

@Composable
internal fun PlayPauseButton(playing: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val fill = focusFill(source)
    val ink = inkOver(fill)
    val shown = rememberSteadyPlaying(playing)
    val progress by animateFloatAsState(
        if (shown.value) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "play-pause",
    )
    val label = quayString(if (shown.value) Res.string.connect_pause else Res.string.connect_play)
    IconButton(
        onClick = {
            shown.toggle()
            onToggle()
        },
        modifier = modifier.size(PlayPauseSize).playerBackdrop(CircleShape)
            .drawBehind { drawRect(playerInk.copy(alpha = fill)) }
            .tvShowsOwnFocus()
            .semantics { contentDescription = label },
        interactionSource = source,
    ) {
        Canvas(Modifier.size(42.dp)) {
            val rounding = Stroke(width = 3.dp.toPx(), join = StrokeJoin.Round)
            for (path in listOf(
                morphIcon(playLeft, pauseLeft, progress, size),
                morphIcon(playRight, pauseRight, progress, size),
            )) {
                drawPath(path, ink)
                drawPath(path, ink, style = rounding)
            }
        }
    }
}

/**
 * What the play button shows: a click turns it over at once and it waits (up to [PENDING_TIMEOUT_MS]) for
 * the player to follow; changes the player makes on its own (buffering, the end, picture in picture's
 * buttons) show once they have held for [SETTLE_MS], so brief stalls don't flick it back and forth.
 */
@Stable
private class SteadyPlaying(initial: Boolean) {
    var value by mutableStateOf(initial)
    var pending by mutableStateOf<Boolean?>(null)

    fun toggle() {
        value = !value
        pending = value
    }
}

@Composable
private fun rememberSteadyPlaying(playing: Boolean): SteadyPlaying {
    val state = remember { SteadyPlaying(playing) }
    LaunchedEffect(playing, state.pending) {
        val pending = state.pending
        if (pending != null && pending != playing) {
            delay(PENDING_TIMEOUT_MS)
        } else if (pending == null) {
            delay(SETTLE_MS)
        }
        state.value = playing
        state.pending = null
    }
    return state
}

private const val SETTLE_MS = 250L
private const val PENDING_TIMEOUT_MS = 1_500L

private val playLeft = listOf(Offset(.27f, .16f), Offset(.57f, .34f), Offset(.57f, .66f), Offset(.27f, .84f))
private val playRight = listOf(Offset(.562f, .335f), Offset(.84f, .5f), Offset(.84f, .5f), Offset(.562f, .665f))
private val pauseLeft = listOf(Offset(.25f, .19f), Offset(.42f, .19f), Offset(.42f, .81f), Offset(.25f, .81f))
private val pauseRight = listOf(Offset(.58f, .19f), Offset(.75f, .19f), Offset(.75f, .81f), Offset(.58f, .81f))

private fun morphIcon(start: List<Offset>, end: List<Offset>, progress: Float, size: Size): Path = Path().apply {
    start.forEachIndexed { index, point ->
        val x = lerp(point.x, end[index].x, progress) * size.width
        val y = lerp(point.y, end[index].y, progress) * size.height
        if (index == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

/**
 * The seeker, for touch and pointer alike: hovering grows the line and thumb, smoothly. A drag grows them at once and
 * ticks under the finger where the device can. Both show the picture a seek would land on and its time, or the time
 * alone without [thumbnails], [previewLift] above the line and at most [previewHeight] tall. Fainter lines show which
 * parts of the video are on hand ([loadedMs]), and a colored one the skip being set ([skipMs]). A finger seeks only
 * once it moves sideways, or on a tap, never on a swipe up from the bottom edge, which brings back the system bars. On
 * a TV ([tv]) the remote can focus it, which grows it as hovering does: left and right move the thumb (see
 * [TvSeeker]), and OK seeks there at once, or plays and pauses ([onPress]) when the thumb is on the playhead. There
 * the pictures are a film of their own ([TvSeekStrip]).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PlayerSeeker(
    positionMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    onScrub: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    loadedMs: List<LongRange> = emptyList(),
    thumbnails: VideoThumbnails? = null,
    previewLift: Dp = 0.dp,
    previewHeight: Dp = 0.dp,
    skipMs: LongRange? = null,
    tv: TvSeeker? = null,
    onPress: () -> Unit = {},
) {
    val scrubbing = rememberUpdatedState(onScrub)
    val haptics = LocalHapticFeedback.current
    var focused by remember { mutableStateOf(false) }
    val seek = rememberUpdatedState(onSeek)
    var drag by remember { mutableStateOf<Float?>(null) }
    var width by remember { mutableIntStateOf(0) }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    // Where on the line a mouse is.
    var pointed by remember { mutableStateOf<Float?>(null) }
    val pending = tv?.pendingMs
    val thumbMs = pending ?: positionMs
    val seekable = durationMs > 0
    val position = share(thumbMs, durationMs)
    val shown = drag ?: position
    val loaded = shares(loadedMs, durationMs)
    val skip = shares(listOfNotNull(skipMs), durationMs).firstOrNull()
    val inset = with(LocalDensity.current) { SeekInset.toPx() }
    val track = SeekTrack(inset, width)
    val growth = rememberSeekGrowth(dragging = drag != null, pointed = hovered || focused)

    // Laid out as just its line, edge to edge, so the HUD's margins measure to what shows; the touch area,
    // the thumb's room at the ends and the preview above spill out around it.
    Box(
        modifier.fillMaxWidth().layout { measurable, constraints ->
            val line = SeekLineHeight.roundToPx()
            val end = SeekInset.roundToPx()
            val touch = SeekTouchHeight.roundToPx()
            val content = measurable.measure(Constraints.fixed(constraints.maxWidth + 2 * end, touch))
            layout(constraints.maxWidth, line) { content.place(-end, (line - touch) / 2) }
        },
    ) {
        // The remote's film shows where it is going, unless there are no pictures for one.
        val previewed = drag ?: pointed ?: position.takeIf { pending != null && thumbnails == null }
        if (previewed != null && seekable) {
            SeekPreview(
                (durationMs * previewed.toDouble()).toLong(),
                thumbnails,
                previewHeight,
                Modifier.over(track.xAt(previewed), previewLift - SeekTouchHeight / 2),
            )
        }
        Canvas(
            Modifier.fillMaxWidth().height(SeekTouchHeight)
                .then(
                    if (tv != null) {
                        // It grows instead of wearing the remote's ring, which would box in the whole line.
                        Modifier.tvShowsOwnFocus().tvSeekKeys(tv, onPress) { now ->
                            // Only once it had focus: it also hears that it has none as it first appears, which must
                            // not end the seek that brought it up.
                            if (focused && !now) tv.commit()
                            focused = now
                        }
                    } else {
                        Modifier
                    },
                )
                .onSizeChanged { width = it.width }
                .hoverable(hover)
                .pointsAt { x -> pointed = x?.let(track::fractionAt) }
                .pointerHoverIcon(PointerIcon.Hand)
                .seekSemantics(quayString(Res.string.player_seek), shown, durationMs) { seek.value(it) }
                .pointerInput(durationMs, width, haptics) {
                    // Until the video knows its length, a seek would land at its start, over where it resumes.
                    if (!seekable) return@pointerInput
                    awaitEachGesture {
                        val ticks = SeekTicks(haptics)
                        seekGesture(
                            track,
                            onStart = { scrubbing.value(true) },
                            onDrag = {
                                drag = it
                                ticks.update(it)
                            },
                            onEnd = {
                                drag = null
                                scrubbing.value(false)
                            },
                        ) { seek.value((durationMs * it.toDouble()).toLong()) }
                    }
                },
        ) {
            drawSeeker(shown, loaded, skip, growth.value)
        }
    }
}

/**
 * 0 for the resting line, 1 for the grown one, while [dragging] or [pointed] at. The latter eases between them without
 * overshooting, so the thumb never outgrows its room at the ends; pressing and letting go still jump, as they always
 * have on touch.
 */
@Composable
private fun rememberSeekGrowth(dragging: Boolean, pointed: Boolean): Animatable<Float, AnimationVector1D> {
    val growth = remember { Animatable(0f) }
    val spec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    var wasDragging by remember { mutableStateOf(false) }
    LaunchedEffect(dragging, pointed) {
        val target = if (dragging || pointed) 1f else 0f
        val pressChanged = dragging != wasDragging
        wasDragging = dragging
        if (pressChanged) growth.snapTo(target) else growth.animateTo(target, spec)
    }
    return growth
}

/** Tells [onPoint] where a mouse is over this, and null once it has left; a finger or pen points at nothing. */
@Composable
private fun Modifier.pointsAt(onPoint: (Float?) -> Unit): Modifier {
    val latest by rememberUpdatedState(onPoint)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse }
                latest(mouse?.position?.x?.takeIf { event.type != PointerEventType.Exit })
            }
        }
    }
}

/**
 * Takes no room and centers this on [x] across what it is in, as far as that is wide enough, [lift] above its top.
 */
private fun Modifier.over(x: Float, lift: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints())
    layout(0, 0) {
        val room = (constraints.maxWidth - placeable.width).coerceAtLeast(0)
        placeable.place((x - placeable.width / 2f).roundToInt().coerceIn(0, room), -placeable.height - lift.roundToPx())
    }
}

/**
 * The seeker as accessibility services see it: at [fraction], and seekable once the video's length is known, as a
 * seek before that would land at its start.
 */
private fun Modifier.seekSemantics(label: String, fraction: Float, durationMs: Long, seek: (Long) -> Unit): Modifier =
    semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
        if (durationMs > 0) {
            setProgress {
                seek((durationMs * it.toDouble()).toLong())
                true
            }
        }
    }

/**
 * The remote on the focused seeker: left and right step the thumb, OK seeks to it or, with the thumb on the playhead,
 * plays and pauses.
 */
private fun Modifier.tvSeekKeys(seeker: TvSeeker, onPress: () -> Unit, onFocus: (Boolean) -> Unit): Modifier =
    focusRequester(seeker.focus)
        .onFocusChanged { onFocus(it.isFocused) }
        .onKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
            when (event.key) {
                Key.DirectionLeft -> seeker.step(forward = false, now = nowMillis())

                Key.DirectionRight -> seeker.step(forward = true, now = nowMillis())

                Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> if (seeker.pendingMs != null) {
                    seeker.commit()
                } else {
                    onPress()
                }

                else -> return@onKeyEvent false
            }
            true
        }
        .focusable()

/** The seeker's line, the room its thumb needs past either end, and its touch area. */
internal val SeekLineHeight = 4.dp
private val SeekInset = 10.dp
private val SeekTouchHeight = 36.dp

/** The skip being set, on the seeker's line. */
private val SkipColor = Color(0xFFFFC04D)

private class SeekTrack(private val inset: Float, private val width: Int) {
    private val span get() = (width - 2 * inset).coerceAtLeast(1f)

    fun fractionAt(x: Float): Float = ((x - inset) / span).coerceIn(0f, 1f)

    fun xAt(fraction: Float): Float = inset + fraction * span
}

/**
 * One press on the seeker: once it starts seeking ([awaitSeekStart]), the thumb follows it ([onDrag]) between [onStart]
 * and [onEnd], and [onSeek] gets the fraction it let go at.
 */
private suspend fun AwaitPointerEventScope.seekGesture(
    track: SeekTrack,
    onStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onEnd: () -> Unit,
    onSeek: (Float) -> Unit,
) {
    val start = awaitSeekStart(awaitFirstDown()) ?: return
    onStart()
    try {
        trackDrag(start, track, onDrag)?.let(onSeek)
    } finally {
        onEnd()
    }
}

/**
 * Where a press on the seeker ([down]) starts seeking from, or null for none. A mouse seeks from the press on. A finger
 * seeks once it has moved past the touch slop more sideways than up or down, or lifts before that (a tap), from the
 * change it did so with. Moving mostly up or down instead, or someone else taking the touch (the system's own
 * gestures, say), leaves the touch alone: a swipe up from the bottom edge is bringing back the system bars.
 */
private suspend fun AwaitPointerEventScope.awaitSeekStart(down: PointerInputChange): PointerInputChange? {
    if (down.type == PointerType.Mouse) return down
    val slop = viewConfiguration.touchSlop
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
        // A cancelled touch ends as an up that something else has already consumed.
        if (change == null || change.isConsumed) return null
        val moved = change.position - down.position
        if (moved.getDistance() > slop) return change.takeIf { abs(moved.x) > abs(moved.y) }
        if (!change.pressed) return change
    }
}

/**
 * Follows the pointer from where it seeks from ([start]) to its release and returns the fraction it let go at, or null
 * when the touch is cancelled instead.
 */
private suspend fun AwaitPointerEventScope.trackDrag(
    start: PointerInputChange,
    track: SeekTrack,
    onDrag: (Float) -> Unit,
): Float? {
    start.consume()
    var value = track.fractionAt(start.position.x)
    onDrag(value)
    var pressed = start.pressed
    while (pressed) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == start.id }
        if (change == null || change.isConsumed) return null
        value = track.fractionAt(change.position.x)
        onDrag(value)
        change.consume()
        pressed = change.pressed
    }
    return value
}

/** How far along a video of [durationMs] the moment [ms] is, from 0 to 1; 0 before its length is known. */
private fun share(ms: Long, durationMs: Long): Float =
    if (durationMs > 0) (ms.toDouble() / durationMs).toFloat().coerceIn(0f, 1f) else 0f

/** The [parts] of a video of [durationMs] as shares of it; none until its length is known. */
private fun shares(parts: List<LongRange>, durationMs: Long): List<ClosedFloatingPointRange<Float>> =
    if (durationMs <= 0) {
        emptyList()
    } else {
        parts.mapNotNull { range ->
            val start = share(range.first, durationMs)
            val end = share(range.last, durationMs)
            (start..end).takeIf { end > start }
        }
    }

/**
 * A light tick each fiftieth of the video a drag passes, at most every [MIN_MS], so the finger feels where it goes.
 */
private class SeekTicks(private val haptics: HapticFeedback) {
    private var segment: Int? = null
    private var last = 0L

    fun update(fraction: Float) {
        val next = (fraction * STEPS).roundToInt()
        val now = nowMillis()
        if (next != segment && now - last >= MIN_MS) {
            if (segment != null) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            segment = next
            last = now
        }
    }

    private companion object {
        const val STEPS = 50
        const val MIN_MS = 35L
    }
}

/**
 * Draws the line, the parts of it on hand ([loaded]), the [skip] being set and the thumb, [growth] of the way from
 * their resting size to their hovered or dragged size.
 */
private fun DrawScope.drawSeeker(
    fraction: Float,
    loaded: List<ClosedFloatingPointRange<Float>>,
    skip: ClosedFloatingPointRange<Float>?,
    growth: Float,
) {
    val inset = SeekInset.toPx()
    val left = Offset(inset, center.y)
    val right = Offset(size.width - inset, center.y)
    fun at(share: Float) = Offset(left.x + (right.x - left.x) * share, center.y)
    val thumb = at(fraction)
    val trackWidth = lerp(SeekLineHeight.toPx(), 6.dp.toPx(), growth)
    drawLine(playerInk.copy(alpha = .28f), left, right, trackWidth, StrokeCap.Round)
    // What has played draws over them, so they show where they reach past it.
    for (part in loaded) {
        drawLine(playerInk.copy(alpha = .5f), at(part.start), at(part.endInclusive), trackWidth, StrokeCap.Round)
    }
    if (thumb.x > left.x) drawLine(playerInk, left, thumb, trackWidth, StrokeCap.Round)
    if (skip != null) {
        val (start, end) = at(skip.start) to at(skip.endInclusive)
        drawLine(SkipColor, start, end, trackWidth)
        // Its ends stand out, however short it is in a long video.
        val tick = Offset(0f, 7.dp.toPx())
        for (edge in listOf(start, end)) drawLine(SkipColor, edge - tick, edge + tick, 2.dp.toPx(), StrokeCap.Round)
    }
    drawCircle(playerInk, lerp(7.dp.toPx(), inset, growth), thumb)
}

internal fun timestamp(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1_000
    val hours = seconds / 3_600
    val minutes = (seconds / 60 % 60).toString().padStart(2, '0')
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:$minutes:$remainder" else "$minutes:$remainder"
}

/** [timestamp] to the tenth of a second, as skips are set. */
internal fun preciseTimestamp(ms: Long): String = timestamp(ms) + "." + ms.coerceAtLeast(0) % 1_000 / 100

@Composable
internal fun PlayerFeedback(cue: PlayerCue?, modifier: Modifier = Modifier) {
    var previous by remember { mutableStateOf<PlayerCue?>(null) }
    SideEffect { if (cue != null) previous = cue }
    Box(modifier.fillMaxSize()) {
        when (val shown = cue ?: previous) {
            is PlayerCue.Seek -> SeekHud(shown, cue is PlayerCue.Seek, Modifier.fillMaxSize())

            is PlayerCue.Volume -> VolumeHud(shown, cue is PlayerCue.Volume, Modifier.align(Alignment.TopCenter))

            is PlayerCue.Zoom -> CueLabel(
                quayString(shown.mode.label),
                cue is PlayerCue.Zoom,
                Modifier.align(Alignment.TopCenter),
            )

            null -> Unit
        }
    }
}

@Composable
private fun SeekHud(seek: PlayerCue.Seek, visible: Boolean, modifier: Modifier = Modifier) {
    val forwards = seek.millis > 0
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(seek.at) {
        pulse.snapTo(0f)
        pulse.animateTo(1f, tween(480))
    }
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width * if (forwards) .87f else .13f, size.height / 2)
            drawCircle(
                playerInk.copy(alpha = .13f * (1f - pulse.value)),
                size.minDimension * (.08f + .48f * pulse.value),
                center,
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(if (forwards) Alignment.CenterEnd else Alignment.CenterStart)
                .padding(horizontal = 48.dp),
            enter = fadeIn(tween(120)) + scaleIn(initialScale = .85f),
            exit = fadeOut(tween(190)) + scaleOut(targetScale = .93f),
        ) {
            Column(
                modifier = Modifier.playerBackdrop(RoundedCornerShape(20.dp), playerShade).padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(if (forwards) Icons.Rounded.FastForward else Icons.Rounded.FastRewind, null, tint = playerInk)
                Text(
                    quayString(
                        Res.string.player_seek_seconds,
                        (if (forwards) "+" else "−") + (abs(seek.millis) / 1_000),
                    ),
                    color = playerInk,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun VolumeHud(volume: PlayerCue.Volume, visible: Boolean, modifier: Modifier = Modifier) {
    val label = if (volume.level <= 0f) {
        quayString(Res.string.player_muted)
    } else {
        quayString(Res.string.player_volume, (volume.level * 100).toInt())
    }
    CueLabel(label, visible, modifier)
}

/** A cue in words, under the top bar: the volume, or the video's size. */
@Composable
private fun CueLabel(text: String, visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible, modifier, enter = fadeIn(tween(150)), exit = fadeOut(tween(200))) {
        Text(
            text = text,
            modifier = Modifier.padding(top = 88.dp).playerBackdrop(CircleShape, playerShade)
                .padding(horizontal = 18.dp, vertical = 7.dp),
            color = playerInk,
        )
    }
}
