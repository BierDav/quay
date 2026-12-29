package quay.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.Job
import org.jetbrains.compose.resources.StringResource
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_close
import quay.ui.resources.player_auto
import quay.ui.resources.player_automatic
import quay.ui.resources.player_autoplay
import quay.ui.resources.player_dismiss
import quay.ui.resources.player_fit
import quay.ui.resources.player_height
import quay.ui.resources.player_no_tracks
import quay.ui.resources.player_normal
import quay.ui.resources.player_off
import quay.ui.resources.player_play_on
import quay.ui.resources.player_resolution
import quay.ui.resources.player_screen
import quay.ui.resources.player_settings
import quay.ui.resources.player_size
import quay.ui.resources.player_skip_tools
import quay.ui.resources.player_speed
import quay.ui.resources.player_track
import quay.ui.resources.player_tracks
import quay.ui.resources.player_unsaved
import quay.ui.resources.player_width
import quay.ui.resources.title_technical_sound
import quay.ui.resources.title_technical_subtitles
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.screens.displayName
import quay.ui.shared.tv.tvRingShape
import quay.ui.shared.tv.tvSnapScroll
import kotlin.math.exp

/** The player's side cards. */
enum class PlayerPanel(val title: StringResource) {
    TRACKS(Res.string.player_tracks),
    SETTINGS(Res.string.player_settings),
    CONNECT(Res.string.player_play_on),
}

/** How the video fills the screen; a platform that scales the video itself (Android) reads the mode alone. */
enum class VideoZoom(val label: StringResource, val contentScale: ContentScale) {
    FIT(Res.string.player_fit, ContentScale.Fit),
    WIDTH(Res.string.player_width, ContentScale.FillWidth),
    HEIGHT(Res.string.player_height, ContentScale.FillHeight),
    SCREEN(Res.string.player_screen, ContentScale.Crop),
}

@Composable
internal fun PlayerOptionsDrawer(
    panel: PlayerPanel?,
    playback: PlayerPlayback,
    next: NextEpisodeState?,
    skips: PlayerSkips?,
    zoom: VideoZoom,
    onZoom: (VideoZoom) -> Unit,
    onDismiss: () -> Unit,
    dismissProgress: Float,
    modifier: Modifier = Modifier,
    extras: PlayerExtras = PlayerExtras.None,
    insets: WindowInsets = WindowInsets(0),
    focus: FocusRequester? = null,
) {
    var previousPanel by remember { mutableStateOf(PlayerPanel.TRACKS) }
    SideEffect { if (panel != null) previousPanel = panel }
    val shown = panel ?: previousPanel
    val visible = panel != null
    val motion = MaterialTheme.motionScheme
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    Box(modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible,
            Modifier.matchParentSize(),
            enter = fadeIn(motion.fastEffectsSpec()),
            exit = fadeOut(motion.fastEffectsSpec()),
        ) {
            val dismiss = quayString(Res.string.player_dismiss)
            Box(
                Modifier.fillMaxSize().graphicsLayer { alpha = 1f - dismissProgress }
                    .background(Color.Black.copy(alpha = .48f))
                    // A tap outside dismisses; a remote's focus stays in the card, never on the scrim.
                    .focusProperties { canFocus = false }
                    .clickable(interactionSource = null, indication = null, onClick = onDismiss)
                    .semantics { contentDescription = dismiss },
            )
        }
        AnimatedVisibility(
            visible = visible,
            // A back swipe pulls the card out the way it came, as far as the swipe has gone.
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                .graphicsLayer { translationX = direction * size.width * dismissProgress },
            enter = slideInHorizontally(motion.defaultSpatialSpec()) { direction * it },
            exit = slideOutHorizontally(motion.fastSpatialSpec()) { direction * it },
        ) {
            PlayerPanelSurface(shown, visible, direction, onDismiss, insets, focus) {
                when (shown) {
                    PlayerPanel.TRACKS -> MediaOptions(playback, onDismiss)

                    PlayerPanel.SETTINGS -> {
                        VideoSizeOptions(zoom, onZoom = onZoom)
                        // A Cast device plays the video on its own, and in the resolution it picks.
                        if (extras.elsewhere?.playing == null) ResolutionOptions(playback)
                        SpeedOptions(playback)
                        if (!playback.trailer) ProfileOptions(next, skips)
                    }

                    PlayerPanel.CONNECT -> with(extras) { ConnectPanel(onDismiss) }
                }
            }
        }
    }
}

/**
 * The side card. A swipe towards the edge it came from pulls it along and, past a good part of its width or flung,
 * dismisses it with a tick as it passes the point of no return; a swipe the other way meets resistance.
 */
@Suppress("LongParameterList") // The card, where it sits, and how it leaves.
@Composable
private fun PlayerPanelSurface(
    panel: PlayerPanel,
    visible: Boolean,
    direction: Int,
    onDismiss: () -> Unit,
    insets: WindowInsets,
    focus: FocusRequester?,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(28.dp)
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    var width by remember { mutableFloatStateOf(1f) }
    var drag by remember { mutableFloatStateOf(0f) }
    var settling by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(visible) {
        if (visible) {
            settling?.cancel()
            drag = 0f
        }
    }
    val flingVelocity = with(density) { DismissVelocity.toPx() }
    val resistance = with(density) { DragResistance.toPx() }
    val threshold = width * DISMISS_SHARE
    Surface(
        modifier = Modifier
            .then(if (focus != null) Modifier.focusTrap(focus) else Modifier)
            .fillMaxHeight()
            .windowInsetsPadding(insets.only(WindowInsetsSides.Vertical + WindowInsetsSides.End))
            .padding(12.dp)
            // Leave room for each group of size and speed choices on a single line.
            .widthIn(max = if (panel == PlayerPanel.SETTINGS) 480.dp else 380.dp)
            .fillMaxWidth(CARD_MAX_SHARE)
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .graphicsLayer { translationX = direction * resisted(drag, resistance) }
            .draggable(
                state = rememberDraggableState { delta ->
                    val before = drag
                    drag += direction * delta
                    if ((before < threshold) != (drag < threshold)) {
                        haptics.performHapticFeedback(
                            if (drag >= threshold) {
                                HapticFeedbackType.GestureThresholdActivate
                            } else {
                                HapticFeedbackType.SegmentTick
                            },
                        )
                    }
                },
                orientation = Orientation.Horizontal,
                onDragStarted = { settling?.cancel() },
                onDragStopped = { velocity ->
                    settling = coroutineContext[Job]
                    if (drag > threshold || (velocity * direction > flingVelocity && drag > 0f)) {
                        onDismiss()
                    } else {
                        animate(
                            drag,
                            0f,
                            animationSpec = spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow),
                        ) {
                                value,
                                _,
                            ->
                            drag = value
                        }
                    }
                },
            )
            .shadow(8.dp, shape, clip = false)
            .playerBackdrop(shape, Color(0xCC282828)),
        color = Color.Transparent,
        contentColor = playerInk,
        shape = shape,
    ) {
        Column(Modifier.fillMaxSize().padding(start = 24.dp, end = 20.dp, top = 24.dp)) {
            Text(
                quayString(panel.title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            val scroll = rememberScrollState()
            Column(
                Modifier.weight(1f).tvSnapScroll(scroll, Orientation.Vertical).verticalScroll(scroll)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { content() }
        }
    }
}

/** How far a drag moved the card: as far as the finger towards the edge, ever less the other way. */
private fun resisted(drag: Float, resistance: Float): Float =
    if (drag >= 0f) drag else -resistance * (1f - exp(drag / resistance))

private val DismissVelocity = 650.dp
private val DragResistance = 24.dp
private const val DISMISS_SHARE = .28f
private const val CARD_MAX_SHARE = .9f

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionGroup(label: String, content: @Composable () -> Unit) {
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { content() }
    }
}

@Composable
private fun VideoSizeOptions(zoom: VideoZoom, onZoom: (VideoZoom) -> Unit) {
    OptionGroup(quayString(Res.string.player_size)) {
        for (mode in VideoZoom.entries) ChoiceChip(quayString(mode.label), mode == zoom, onClick = { onZoom(mode) })
    }
}

@Composable
private fun ResolutionOptions(playback: PlayerPlayback) {
    val resolutions = playback.resolutions
    if (resolutions.size < 2) return
    OptionGroup(quayString(Res.string.player_resolution)) {
        ChoiceChip(quayString(Res.string.player_auto), playback.resolution == null, onClick = {
            playback.selectResolution(null)
        })
        for (resolution in resolutions) {
            ChoiceChip(resolution.displayName(), playback.resolution == resolution, onClick = {
                playback.selectResolution(resolution)
            })
        }
    }
}

@Composable
private fun MediaOptions(playback: PlayerPlayback, onClose: () -> Unit) {
    val tracks = playback.tracks
    val subtitles = tracks.filter { it.kind == PlayerTrackKind.TEXT }
    val audio = tracks.filter { it.kind == PlayerTrackKind.AUDIO }
    if (subtitles.isEmpty() && audio.size <= 1) {
        NoTrackChoices(onClose)
        return
    }
    if (subtitles.isNotEmpty()) {
        val automatic = playback.automaticTrack(PlayerTrackKind.TEXT)
        OptionGroup(quayString(Res.string.title_technical_subtitles)) {
            if (automatic != null) {
                ChoiceChip(quayString(Res.string.player_automatic), automatic, onClick = {
                    playback.selectAutomaticTrack(PlayerTrackKind.TEXT)
                })
            }
            ChoiceChip(
                quayString(Res.string.player_off),
                automatic != true && subtitles.none {
                    it.selected
                },
                onClick = playback::turnOffSubtitles,
            )
            TrackChips(subtitles, playback::selectTrack)
        }
    }
    if (audio.size > 1) {
        val automatic = playback.automaticTrack(PlayerTrackKind.AUDIO)
        OptionGroup(quayString(Res.string.title_technical_sound)) {
            if (automatic != null) {
                ChoiceChip(quayString(Res.string.player_automatic), automatic, onClick = {
                    playback.selectAutomaticTrack(PlayerTrackKind.AUDIO)
                })
            }
            TrackChips(audio, playback::selectTrack)
        }
    }
}

/** Says there is nothing to choose, with something to focus, so a remote that opened the panel can close it. */
@Composable
private fun NoTrackChoices(onClose: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            quayString(Res.string.player_no_tracks),
            style = MaterialTheme.typography.bodyMedium,
            color = playerInk.copy(alpha = .72f),
        )
        TextButton(onClick = onClose, colors = ButtonDefaults.textButtonColors(contentColor = playerInk)) {
            Text(quayString(Res.string.action_close))
        }
    }
}

@Composable
private fun TrackChips(tracks: List<PlayerTrack>, onSelect: (PlayerTrack) -> Unit) {
    tracks.forEachIndexed { index, track ->
        val label = track.displayLabel()
        val duplicates = tracks.count { it.displayLabel() == label }
        val name = if (duplicates > 1 || label.isEmpty()) {
            listOf(label, quayString(Res.string.player_track, index + 1)).filter(String::isNotEmpty).joinToString(" · ")
        } else {
            label
        }
        ChoiceChip(name, track.selected, onClick = { onSelect(track) })
    }
}

private fun PlayerTrack.displayLabel(): String {
    val languageName = language?.takeUnless { it.isBlank() || it == "und" }
        ?.let(::displayLanguage).orEmpty()
    val trackName = label?.takeUnless { it.matches(Regex("audio_\\d+")) }.orEmpty()
    return listOf(languageName, trackName).filter(String::isNotBlank).distinct().joinToString(" · ")
}

@Composable
private fun SpeedOptions(playback: PlayerPlayback) {
    OptionGroup(quayString(Res.string.player_speed)) {
        for (rate in listOf(0.75f, 1f, 1.25f, 1.5f, 2f)) {
            ChoiceChip(
                if (rate ==
                    1f
                ) {
                    quayString(Res.string.player_normal)
                } else {
                    "$rate×"
                },
                playback.speed == rate,
                onClick = {
                    playback.speed = rate
                },
            )
        }
    }
}

/** What the profile that watches turned on: the next episode starting by itself, and the tools that set skips. */
@Composable
private fun ProfileOptions(next: NextEpisodeState?, skips: PlayerSkips?) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        next?.autoplay?.let {
            ProfileOption(quayString(Res.string.player_autoplay), it, next.autoplayUnsaved, next::setAutoplay)
        }
        skips?.tools?.let {
            ProfileOption(quayString(Res.string.player_skip_tools), it, skips.toolsUnsaved, skips::showTools)
        }
    }
}

/** One of the profile's settings; the whole row switches it. [unsaved] says so when the server didn't take it. */
@Composable
private fun ProfileOption(label: String, on: Boolean, unsaved: Boolean, onChange: (Boolean) -> Unit) = Column {
    Row(
        // Its label lines up with the card's other headings, and what shows a press or focus reaches past it.
        Modifier.reachingPast(12.dp).fillMaxWidth().tvRingShape(12.dp).clip(RoundedCornerShape(12.dp))
            .toggleable(on, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(
            checked = on,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF141414),
                checkedTrackColor = playerInk,
                uncheckedThumbColor = playerInk.copy(alpha = .72f),
                uncheckedTrackColor = Color.White.copy(alpha = .14f),
                uncheckedBorderColor = playerInk.copy(alpha = .38f),
            ),
        )
    }
    if (unsaved) {
        Text(
            quayString(Res.string.player_unsaved),
            // Clear of the ring around the row above, while a remote is on it.
            Modifier.padding(top = 4.dp),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** Laid out as wide as there is room for, but [by] wider than that at both ends. */
private fun Modifier.reachingPast(by: Dp): Modifier = layout { measurable, constraints ->
    val more = by.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = 2 * more))
    layout(placeable.width - 2 * more, placeable.height) { placeable.place(-more, 0) }
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = MaterialTheme.motionScheme
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    val corner by animateDpAsState(
        targetValue = when {
            pressed -> 8.dp
            selected -> 24.dp
            else -> 12.dp
        },
        animationSpec = motion.fastSpatialSpec(),
        label = "choice-corner",
    )
    val horizontalPad by animateDpAsState(
        targetValue = when {
            pressed -> 22.dp
            selected -> 19.dp
            else -> 14.dp
        },
        animationSpec = motion.fastSpatialSpec(),
        label = "choice-pad",
    )
    val container by animateColorAsState(
        targetValue = when {
            selected -> playerInk
            hovered -> Color.White.copy(alpha = 0.22f)
            else -> Color.White.copy(alpha = 0.14f)
        },
        animationSpec = motion.fastEffectsSpec(),
        label = "choice-container",
    )
    val content by animateColorAsState(
        targetValue = if (selected) Color(0xFF141414) else playerInk,
        animationSpec = motion.fastEffectsSpec(),
        label = "choice-content",
    )
    val shape = RoundedCornerShape(corner)
    Box(
        modifier = modifier
            .tvRingShape(corner)
            .clip(shape)
            .background(container)
            .hoverable(interactionSource)
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = androidx.compose.material3.ripple(),
                role = Role.Button,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                    onClick()
                },
            )
            .padding(horizontal = horizontalPad, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = content, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * The card as a TV remote sees it: [focus] moves focus into it, and the D-pad can't move focus out of it, so the HUD
 * behind it is out of reach. Focus asked for elsewhere (the panel's opener, once it closes) still leaves.
 */
private fun Modifier.focusTrap(focus: FocusRequester): Modifier = focusRequester(focus)
    .focusProperties { onExit = { if (requestedFocusDirection != FocusDirection.Enter) cancelFocusChange() } }
    .focusGroup()
