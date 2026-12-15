package quay.ui.shared.connect

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.SelectableMenuItemColors
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_pause
import quay.ui.resources.connect_play
import quay.ui.resources.connect_title

/**
 * The bar's content: the show's cover, what plays with its episode beside it, the device it plays on and
 * play/pause. Its fill, the gestures (seek sideways, open and close up and down), the tap and the shape are the
 * caller's. While a drag seeks, the device line shows the time it seeks to. [stagger] fades the parts in one after
 * another as the bar arrives; while [expanded], the cover shows that a tap folds the bar again.
 */
@Composable
internal fun ConnectBar(
    connect: QuayConnect,
    playing: RemotePlayback,
    state: BarState,
    look: ConnectLook,
    sizes: BarSizes,
    modifier: Modifier = Modifier,
    stagger: List<Float> = List(STAGGERED) { 1f },
    expanded: Boolean = false,
) {
    Row(
        modifier.fillMaxSize().padding(start = sizes.inset, end = (sizes.height - PLAY_SIZE) / 2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ConnectCover(
            look,
            corner = sizes.coverCorner,
            modifier = Modifier.height(sizes.cover).staggered(stagger[0]),
        ) { CollapseHint(expanded) }
        Column(Modifier.weight(1f).staggered(stagger[1]), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            AnimatedTitle(playing)
            SeekOrDevice(playing, state, look)
        }
        PlayPauseToggle(connect, playing, look, Modifier.staggered(stagger[2]))
    }
}

/** Over the cover while the bar is open: a slight dim and a chevron pointing down, for the tap that folds it. */
@Composable
private fun BoxScope.CollapseHint(visible: Boolean) {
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
                Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(HINT_SIZE).animateEnterExit(
                    enter = scaleIn(motion.defaultSpatialSpec(), initialScale = 0.4f) +
                        slideInVertically(motion.defaultSpatialSpec()) { -it / 2 },
                    exit = scaleOut(motion.fastSpatialSpec(), targetScale = 0.4f) +
                        slideOutVertically(motion.fastSpatialSpec()) { -it / 2 },
                ),
            )
        }
    }
}

/** The device line, or while a drag seeks, the time it seeks to. */
@Composable
private fun SeekOrDevice(playing: RemotePlayback, state: BarState, look: ConnectLook) {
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
            val to = (state.seek.fraction ?: 0f) * playing.durationSeconds
            Text(
                "${formatPlaybackTime(to)} / ${formatPlaybackTime(playing.durationSeconds)}",
                style = MaterialTheme.typography.labelLarge.tabular(),
                color = look.tint.accent,
                maxLines = 1,
            )
        } else {
            DeviceLine(playing.device, look.tint.accent)
        }
    }
}

/** The device it plays on, in [accent], starting where the title does; it slides to the next one as playback moves. */
@Composable
private fun DeviceLine(device: ConnectDevice, accent: Color) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = device,
        contentKey = { it.id },
        transitionSpec = { slideUp(motion) },
        label = "device",
    ) {
        Text(
            it.name,
            style = MaterialTheme.typography.bodySmall,
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(DEVICE_LINE_TAG),
        )
    }
}

/** The title and episode, sliding up into place when another title starts. */
@Composable
private fun AnimatedTitle(playing: RemotePlayback) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = playing.playback.title to playing.playback.subtitle,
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
 * The show's cover in a 16:9 frame, crossfading to the next title's and tinted while it loads, with [overlay]
 * drawn over it inside its corners.
 */
@Composable
internal fun ConnectCover(
    look: ConnectLook,
    corner: Dp,
    modifier: Modifier = Modifier,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(corner)).background(look.tint.progress)) {
        Crossfade(look.artwork, animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(), label = "cover") {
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

/**
 * The wide window's device select while nothing plays elsewhere: the active device's icon and name (or this one's)
 * and a caret, opening a menu of every device. Picking one moves playback there.
 */
@Composable
internal fun DeviceChip(host: ConnectHost, state: BarState, label: ConnectDevice?, modifier: Modifier = Modifier) {
    val motion = MaterialTheme.motionScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        when {
            pressed -> PRESSED_SCALE
            hovered -> HOVERED_SCALE
            else -> 1f
        },
        motion.fastSpatialSpec(),
        label = "chip-scale",
    )
    val turn by animateFloatAsState(if (host.menuOpen) 180f else 0f, motion.fastSpatialSpec(), label = "caret")
    val tint = MaterialTheme.colorScheme.primary
    Box(modifier) {
        Row(
            Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .clickable(
                    interactionSource = interaction,
                    indication = ripple(),
                    role = Role.DropdownList,
                    onClickLabel = quayString(Res.string.connect_title),
                ) { host.menuOpen = !host.menuOpen }
                .testTag(CHIP_TAG)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ChipDevice(label, tint)
            Icon(
                Icons.Rounded.ArrowDropDown,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = turn },
            )
        }
        DropdownMenu(
            expanded = host.menuOpen,
            onDismissRequest = { host.menuOpen = false },
            shape = RoundedCornerShape(MENU_CORNER),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            ConnectDeviceMenu(
                host.connect,
                state.devices,
                state.online,
                onPick = { host.menuOpen = false },
                Modifier.widthIn(min = MENU_MIN_WIDTH, max = MENU_MAX_WIDTH),
            )
        }
    }
}

/** The chip's device, sliding to the next one as playback moves. */
@Composable
private fun ChipDevice(label: ConnectDevice?, tint: Color) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = label,
        contentKey = { it?.id },
        transitionSpec = { slideUp(motion) },
        label = "chip-device",
    ) { device ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            device?.let { Icon(it.kind.icon(), null, Modifier.size(20.dp), tint = tint) }
            Text(
                device?.name ?: quayString(Res.string.connect_title),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp),
            )
        }
    }
}

/** In from below and out above on the theme's springs, for a title or device giving way to the next. */
private fun AnimatedContentTransitionScope<*>.slideUp(motion: MotionScheme): ContentTransform =
    (fadeIn(motion.defaultEffectsSpec()) + slideInVertically(motion.defaultSpatialSpec()) { it })
        .togetherWith(fadeOut(motion.fastEffectsSpec()) + slideOutVertically(motion.defaultSpatialSpec()) { -it })
        .using(SizeTransform(clip = false))

/**
 * The devices to pick from, as the wide window's menu and the open bar list them: every device that can play, its
 * icon, name and what it plays, the active one selected with a check that springs in. They arrive one after
 * another. The caller sets the width and may set the [colors] for the surface the items sit on.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ConnectDeviceMenu(
    connect: QuayConnect,
    devices: List<ConnectDevice>,
    online: Boolean,
    onPick: (ConnectDevice) -> Unit,
    modifier: Modifier = Modifier,
    colors: SelectableMenuItemColors = MenuDefaults.selectableItemColors(),
) {
    val motion = MaterialTheme.motionScheme
    val playable = devices.filter { it.canPlay }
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
            val appear = remember { Animatable(0f) }
            LaunchedEffect(Unit) {
                // A short stagger: each item starts a beat after the one above, on the theme's spring.
                delay(STAGGER_MS * index)
                appear.animateTo(1f, motion.fastSpatialSpec())
            }
            SelectableDropdownMenuItem(
                selected = device.active,
                onClick = {
                    if (!device.active) connect.activate(device)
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
                    AnimatedVisibility(
                        visible = device.active,
                        enter = scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                        exit = scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                    ) { Icon(Icons.Rounded.Check, contentDescription = null) }
                },
                modifier = Modifier.graphicsLayer {
                    alpha = appear.value
                    translationY = (1f - appear.value) * STAGGER_RISE.toPx()
                },
            )
        }
    }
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
internal fun Modifier.staggered(progress: Float): Modifier = graphicsLayer {
    alpha = progress.coerceIn(0f, 1f)
    translationY = (1f - progress) * STAGGER_RISE.toPx()
}

/** Digits of one width, so times don't jitter as they count. */
internal fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

internal const val CHIP_TAG = "connect-device-chip"
internal const val DEVICE_LINE_TAG = "connect-device-line"
internal const val HINT_TAG = "connect-collapse-hint"

/** Enough dim that the white chevron keeps 3:1 even over a sunlit cover. */
private const val HINT_DIM = 0.45f
private val HINT_SIZE = 24.dp
private val MENU_MIN_WIDTH = 240.dp
private val MENU_MAX_WIDTH = 360.dp
internal val PLAY_SIZE = 48.dp
private const val ICON_SHARE = 0.55f
private const val PRESSED_SCALE = 0.92f
private const val HOVERED_SCALE = 1.04f
internal val MENU_CORNER = 20.dp
private val TITLE_GAP = 6.dp
private const val TITLE_SHARE = 0.4f
internal const val STAGGERED = 3
private const val STAGGER_MS = 40L
private val STAGGER_RISE = 8.dp
