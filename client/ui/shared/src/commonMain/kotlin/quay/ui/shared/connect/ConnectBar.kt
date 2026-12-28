package quay.ui.shared.connect

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.SelectableMenuItemColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.ConnectDevice
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_device_offline
import quay.ui.resources.connect_open_title
import quay.ui.resources.connect_pause
import quay.ui.resources.connect_play
import quay.ui.resources.connect_this_device
import quay.ui.resources.connect_through_hide
import quay.ui.resources.connect_through_show
import quay.ui.resources.connect_watch_on
import quay.ui.shared.screens.rememberShimmer
import quay.ui.shared.screens.shimmerBlock
import quay.ui.shared.tv.LocalTvMode

/**
 * The bar's content: the show's cover, what plays with its episode beside it, the device it plays on and
 * play/pause. Its fill, the gestures (seek sideways, open and close up and down), the tap and the shape are the
 * caller's. While a drag seeks, the device line shows the time it seeks to. [stagger] fades the parts in one after
 * another as the bar arrives; while [expanded], the cover is a button to the show's page ([onOpenTitle]).
 *
 * With nothing [playing] on it, the bar is a quiet device select: the [device] to watch on, its icon where the cover
 * goes and a caret where play/pause goes.
 */
@Composable
internal fun ConnectBar(
    connect: QuayConnect,
    playing: RemotePlayback?,
    device: ConnectDevice,
    state: BarState,
    look: ConnectLook,
    sizes: BarSizes,
    modifier: Modifier = Modifier,
    stagger: List<Float> = List(STAGGERED) { 1f },
    expanded: Boolean = false,
    onOpenTitle: (() -> Unit)? = null,
) {
    val opens = expanded && playing != null && onOpenTitle != null
    val openLabel = playing?.let { quayString(Res.string.connect_open_title, it.playback.title) }.orEmpty()
    Row(
        modifier.fillMaxSize().padding(start = sizes.inset, end = (sizes.height - PLAY_SIZE) / 2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ConnectCover(
            look,
            corner = sizes.coverCorner,
            playing = playing != null,
            modifier = Modifier.height(sizes.cover).staggered(stagger[0]).then(
                if (opens) {
                    Modifier.clip(RoundedCornerShape(sizes.coverCorner))
                        .clickable(role = Role.Button, onClickLabel = openLabel, onClick = onOpenTitle)
                        .testTag(COVER_TAG)
                } else {
                    Modifier
                },
            ),
        ) {
            val icon = when {
                playing == null -> device.kind.icon()
                look.artwork != null || look.coming || opens -> null
                else -> Icons.Rounded.Movie
            }
            CoverIcon(icon, look.tint.accent)
            OpenHint(opens)
        }
        Column(Modifier.weight(1f).staggered(stagger[1]), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            AnimatedTitle(playing)
            SeekOrDevice(playing, device, state, look, isThis = device.id == connect.identity.id)
        }
        Box(Modifier.size(PLAY_SIZE).staggered(stagger[2]), contentAlignment = Alignment.Center) {
            if (playing != null) {
                PlayPauseToggle(connect, playing, look)
            } else if (state.online) {
                OpenCaret(expanded)
            }
        }
    }
}

/** Over the empty cover, in the accent: the device's icon or a film's; it fades as a cover takes over. */
@Composable
private fun BoxScope.CoverIcon(icon: ImageVector?, accent: Color) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = icon,
        modifier = Modifier.matchParentSize(),
        transitionSpec = { fadeIn(motion.defaultEffectsSpec()).togetherWith(fadeOut(motion.fastEffectsSpec())) },
        contentAlignment = Alignment.Center,
        label = "cover-icon",
    ) { shown ->
        // Its own box: the cover's size passes down as a fixed one, which would blow the icon up to fill it.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (shown != null) {
                Icon(shown, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/** The idle bar's caret: up, the way the bar opens, turning down while it is open. */
@Composable
private fun OpenCaret(expanded: Boolean) {
    val turn by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    Icon(
        Icons.Rounded.KeyboardArrowUp,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = turn },
    )
}

/** Over the cover while the bar is open: a slight dim and an arrow, for the tap that opens the show's page. */
@Composable
private fun BoxScope.OpenHint(visible: Boolean) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.matchParentSize(),
        enter = fadeIn(motion.defaultEffectsSpec()),
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = HINT_DIM)).testTag(HINT_TAG),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.OpenInNew,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(HINT_SIZE).animateEnterExit(
                    enter = scaleIn(motion.defaultSpatialSpec(), initialScale = 0.4f) +
                        slideInVertically(motion.defaultSpatialSpec()) { it / 2 },
                    exit = scaleOut(motion.fastSpatialSpec(), targetScale = 0.4f) +
                        slideOutVertically(motion.fastSpatialSpec()) { it / 2 },
                ),
            )
        }
    }
}

/** The device line, or while a drag seeks, the time it seeks to. */
@Composable
private fun SeekOrDevice(
    playing: RemotePlayback?,
    device: ConnectDevice,
    state: BarState,
    look: ConnectLook,
    isThis: Boolean,
) {
    val seeking = state.seek.fraction
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = seeking != null,
        transitionSpec = {
            (fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.fastSpatialSpec()) { it / 2 })
                .togetherWith(
                    fadeOut(motion.fastEffectsSpec()) + slideOutVertically(motion.fastSpatialSpec()) { -it / 2 },
                )
        },
        label = "seek-or-device",
    ) { scrubbing ->
        if (scrubbing) {
            val duration = playing?.durationSeconds ?: 0.0
            val to = (state.seek.fraction ?: 0f) * duration
            Text(
                "${formatPlaybackTime(to)} / ${formatPlaybackTime(duration)}",
                style = MaterialTheme.typography.labelLarge.tabular(),
                color = look.tint.accent,
                maxLines = 1,
            )
        } else {
            DeviceLine(device, isThis, state.online, look.tint.accent)
        }
    }
}

/**
 * The device it plays on (or will), in [accent], starting where the title does; it slides to the next one as
 * playback moves. This device goes by "This device".
 */
@Composable
private fun DeviceLine(device: ConnectDevice, isThis: Boolean, online: Boolean, accent: Color) {
    val here = quayString(Res.string.connect_this_device)
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = device,
        contentKey = { it.id },
        transitionSpec = { slideUp(motion) },
        label = "device",
    ) {
        Text(
            when {
                !online -> quayString(Res.string.connect_device_offline, it.name)
                it.id == device.id && isThis -> here
                else -> it.name
            },
            style = MaterialTheme.typography.bodySmall,
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(DEVICE_LINE_TAG),
        )
    }
}

/** The title and episode, sliding up into place when another title starts; "Watch on" while nothing plays. */
@Composable
private fun AnimatedTitle(playing: RemotePlayback?) {
    val motion = MaterialTheme.motionScheme
    val idle = quayString(Res.string.connect_watch_on)
    AnimatedContent(
        targetState = playing?.let { it.playback.title to it.playback.subtitle } ?: (idle to null),
        transitionSpec = { slideUp(motion) },
        label = "title",
    ) { (title, subtitle) -> TitleLine(title, subtitle) }
}

/**
 * The title in a bold weight and, after it on the same line, the episode in the same colour but the thinnest
 * weight. The title gives way first: the episode keeps its room unless the title would shrink below [TITLE_SHARE]
 * of the line.
 */
@Composable
internal fun TitleLine(title: String, subtitle: String?, modifier: Modifier = Modifier) {
    Layout(
        content = {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Light),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val gap = TITLE_GAP.roundToPx()
        val titleWants = measurables[0].maxIntrinsicWidth(constraints.maxHeight)
        val second = measurables.getOrNull(1)?.let {
            val room = width - gap - minOf(titleWants, (width * TITLE_SHARE).toInt())
            it.measure(Constraints(maxWidth = room.coerceAtLeast(0)))
        }
        val first = measurables[0].measure(
            Constraints(maxWidth = (width - (second?.let { it.width + gap } ?: 0)).coerceAtLeast(0)),
        )
        val baseline = maxOf(first[FirstBaseline], second?.get(FirstBaseline) ?: 0)
        val height = maxOf(
            baseline - first[FirstBaseline] + first.height,
            second?.let { baseline - it[FirstBaseline] + it.height } ?: 0,
        )
        layout(width, height) {
            first.place(0, baseline - first[FirstBaseline])
            second?.place(first.width + gap, baseline - second[FirstBaseline])
        }
    }
}

/**
 * The show's cover in a 16:9 frame, crossfading to the next title's, with [overlay] drawn over it inside its corners.
 * While something is [playing], a tile lighter than either of the bar's fills holds its place, shimmering as long as
 * the cover may still come.
 */
@Composable
internal fun ConnectCover(
    look: ConnectLook,
    corner: Dp,
    playing: Boolean,
    modifier: Modifier = Modifier,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val motion = MaterialTheme.motionScheme
    val tile by animateFloatAsState(if (playing) 1f else 0f, motion.defaultEffectsSpec(), label = "tile")
    val fill = lerp(look.tint.progress, look.tint.tile, tile)
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(corner)).background(fill)) {
        AnimatedVisibility(
            // On a TV every frame costs a whole screen, so the tile keeps still there.
            visible = look.coming && !LocalTvMode.current,
            enter = fadeIn(motion.defaultEffectsSpec()),
            exit = fadeOut(motion.defaultEffectsSpec()),
        ) {
            Box(Modifier.fillMaxSize().shimmerBlock(rememberShimmer(), Color.Transparent, look.tint.shimmer, 0.dp))
        }
        Crossfade(look.artwork, animationSpec = motion.defaultEffectsSpec(), label = "cover") {
            if (it != null) {
                Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
        }
        overlay()
    }
}

/**
 * Play/pause the Material 3 Expressive way: a circle while paused, a rounded square while it plays, morphing with
 * the theme's spring; a press squishes it and the icon turns into the other.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PlayPauseToggle(
    connect: QuayConnect,
    playing: RemotePlayback,
    look: ConnectLook,
    modifier: Modifier = Modifier,
    size: Dp = PLAY_SIZE,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val scale by animateFloatAsState(
        when {
            pressed -> PRESSED_SCALE
            hovered -> HOVERED_SCALE
            else -> 1f
        },
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "play-scale",
    )
    val colors = IconButtonDefaults.filledIconToggleButtonColors(
        containerColor = look.tint.accent,
        contentColor = look.tint.sheet,
        checkedContainerColor = look.tint.accent,
        checkedContentColor = look.tint.sheet,
    )
    FilledIconToggleButton(
        checked = !playing.paused,
        onCheckedChange = { play -> if (play) connect.resume(playing.device) else connect.pause(playing.device) },
        shapes = IconButtonDefaults.toggleableShapes(),
        colors = colors,
        interactionSource = interaction,
        modifier = modifier.size(size).graphicsLayer {
            scaleX = scale
            scaleY = scale
        },
    ) { PlayPauseIcon(playing.paused, Modifier.size(size * ICON_SHARE)) }
}

/** Play or pause, turning and scaling into the other as the state changes. */
@Composable
internal fun PlayPauseIcon(paused: Boolean, modifier: Modifier = Modifier) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = paused,
        transitionSpec = {
            (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.4f))
                .togetherWith(
                    fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.4f),
                )
                .using(SizeTransform(clip = false))
        },
        contentAlignment = Alignment.Center,
        label = "play-pause",
    ) { showPlay ->
        Icon(
            if (showPlay) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
            contentDescription = quayString(if (showPlay) Res.string.connect_play else Res.string.connect_pause),
            modifier = modifier,
        )
    }
}

/** In from below and out above on the theme's springs, for a title or device giving way to the next. */
private fun AnimatedContentTransitionScope<*>.slideUp(motion: MotionScheme): ContentTransform =
    (fadeIn(motion.defaultEffectsSpec()) + slideInVertically(motion.defaultSpatialSpec()) { it })
        .togetherWith(fadeOut(motion.fastEffectsSpec()) + slideOutVertically(motion.defaultSpatialSpec()) { -it })
        .using(SizeTransform(clip = false))

/**
 * The devices to pick from, as the open bar lists them: every device that can play, its icon, name and what it
 * plays, the [selected] one with a check that springs in. Picking one is [QuayConnect.pick]. They arrive one after
 * another. The caller sets the width and may set the [colors] for the surface the items sit on.
 *
 * A device that reaches receivers this one can only cast to through it ([through], by device ID) has an arrow at its
 * row's end; the arrow unfolds those receivers under the row, and picking one is [onPickThrough]. A device that casts
 * to one of them now shows them unfolded.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ConnectDeviceMenu(
    connect: QuayConnect,
    devices: List<ConnectDevice>,
    online: Boolean,
    selected: String?,
    onPick: (ConnectDevice) -> Unit,
    modifier: Modifier = Modifier,
    colors: SelectableMenuItemColors = MenuDefaults.selectableItemColors(),
    through: Map<String, List<CastTarget>> = emptyMap(),
    onPickThrough: (CastTarget) -> Unit = {},
) {
    val motion = MaterialTheme.motionScheme
    val playable = devices.filter { it.canPlay }
    // Which devices the list unfolded or folded by hand; the others follow whether they cast to one of theirs.
    val unfolded = remember { mutableStateMapOf<String, Boolean>() }
    Column(modifier) {
        if (!online || playable.none { it.id != connect.identity.id }) {
            Text(
                connectEmptyMessage(online),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp).widthIn(max = 280.dp),
            )
        }
        playable.forEachIndexed { index, device ->
            val appear = rememberArrival(index)
            val picked = device.id == selected
            val receivers = through[device.id].orEmpty()
            val open = unfolded[device.id] ?: receivers.any { it.selected }
            SelectableDropdownMenuItem(
                selected = picked,
                onClick = {
                    Usage.feature("connect", if (device.id == connect.identity.id) "this device" else "other device")
                    connect.pick(device)
                    onPick(device)
                },
                text = { Text(device.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingText = {
                    Text(
                        deviceStatus(connect, device, device.id == connect.identity.id),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                shapes = MenuDefaults.itemShape(index, playable.size),
                colors = colors,
                leadingIcon = { Icon(device.kind.icon(), contentDescription = null) },
                selectedLeadingIcon = { Icon(device.kind.icon(), contentDescription = null) },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AnimatedVisibility(
                            visible = picked,
                            enter = scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                            exit = scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                        ) { Icon(Icons.Rounded.Check, contentDescription = null) }
                        if (receivers.isNotEmpty()) {
                            ThroughArrow(device, open, onToggle = { unfolded[device.id] = !open })
                        }
                    }
                },
                modifier = Modifier.staggered { appear.value },
            )
            AnimatedVisibility(
                visible = open && receivers.isNotEmpty(),
                enter = expandVertically(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
            ) {
                Column(Modifier.padding(start = THROUGH_INDENT).testTag(throughListTag(device.id))) {
                    receivers.forEachIndexed { i, target ->
                        CastTargetItem(target, i, receivers.size, colors, pick = onPickThrough)
                    }
                }
            }
        }
    }
}

/** The arrow at the end of [device]'s row that unfolds ([open]) or folds what it casts to for this device. */
@Composable
private fun ThroughArrow(device: ConnectDevice, open: Boolean, onToggle: () -> Unit) {
    val turn by animateFloatAsState(
        if (open) QUARTER_TURN else 0f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "through-arrow",
    )
    val label = quayString(
        if (open) Res.string.connect_through_hide else Res.string.connect_through_show,
        device.name,
    )
    IconButton(onClick = onToggle, modifier = Modifier.testTag(throughArrowTag(device.id))) {
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = label,
            modifier = Modifier.graphicsLayer { rotationZ = turn },
        )
    }
}

/**
 * How far the open list's item at [index] has arrived, 0 to 1: a short stagger, each item starting a beat after the
 * one above, on the theme's spring.
 */
@Composable
internal fun rememberArrival(index: Int): Animatable<Float, AnimationVector1D> {
    val appear = remember { Animatable(0f) }
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    LaunchedEffect(Unit) {
        delay(STAGGER_MS * index)
        appear.animateTo(1f, spec)
    }
    return appear
}

/** The time a drag seeks to, in a bubble riding above the finger. */
@Composable
internal fun SeekBubble(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.inverseSurface)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.tabular(),
            color = MaterialTheme.colorScheme.inverseOnSurface,
            maxLines = 1,
        )
    }
}

/**
 * [count] values that rise from 0 to 1 one after another whenever [key] becomes non-null: the bar's parts
 * arriving. A short beat apart; each on the theme's spring.
 */
@Composable
internal fun rememberStagger(key: Any?, count: Int = STAGGERED): List<Float> {
    val values = remember { List(count) { Animatable(0f) } }
    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(key != null) {
        if (key == null) return@LaunchedEffect
        values.forEach { it.snapTo(0f) }
        values.forEachIndexed { index, value ->
            launch {
                delay(STAGGER_MS * index)
                value.animateTo(1f, spec)
            }
        }
    }
    return values.map { it.value }
}

/** Fades and lifts a part in as [progress] goes from 0 to 1. */
internal fun Modifier.staggered(progress: Float): Modifier = staggered { progress }

/** Fades and lifts a part in as [progress] goes from 0 to 1, read as it draws. */
internal fun Modifier.staggered(progress: () -> Float): Modifier = graphicsLayer {
    val p = progress()
    alpha = p.coerceIn(0f, 1f)
    translationY = (1f - p) * STAGGER_RISE.toPx()
}

/** Digits of one width, so times don't jitter as they count. */
internal fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

internal const val DEVICE_LINE_TAG = "connect-device-line"

/** The arrow that unfolds what the device [deviceId] casts to for this one. */
internal fun throughArrowTag(deviceId: String) = "connect-through-arrow-$deviceId"

/** What the device [deviceId] casts to for this one, unfolded under its row. */
internal fun throughListTag(deviceId: String) = "connect-through-$deviceId"

private val THROUGH_INDENT = 24.dp
private const val QUARTER_TURN = 90f
internal const val HINT_TAG = "connect-open-hint"

/** The open bar's cover, a button to the show's page. */
internal const val COVER_TAG = "connect-cover"

/** Enough dim that the white arrow keeps 3:1 even over a sunlit cover. */
private const val HINT_DIM = 0.45f
private val HINT_SIZE = 24.dp
internal val PLAY_SIZE = 48.dp
private const val ICON_SHARE = 0.55f
private const val PRESSED_SCALE = 0.92f
private const val HOVERED_SCALE = 1.04f
private val TITLE_GAP = 6.dp
private const val TITLE_SHARE = 0.4f
internal const val STAGGERED = 3
private const val STAGGER_MS = 40L
private val STAGGER_RISE = 8.dp
