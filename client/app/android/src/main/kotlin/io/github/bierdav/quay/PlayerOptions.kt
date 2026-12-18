package io.github.bierdav.quay

import android.os.Build
import android.view.HapticFeedbackConstants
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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import kotlinx.coroutines.Job
import java.util.Locale
import kotlin.math.exp

@Composable
internal fun PlayerOptionsDrawer(
    panel: PlayerPanel?,
    remote: Boolean,
    playback: PhonePlayback,
    intro: IntroInterval?,
    zoom: VideoZoom,
    onZoom: (VideoZoom) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var previousPanel by remember { mutableStateOf(PlayerPanel.TRACKS) }
    SideEffect { if (panel != null) previousPanel = panel }
    val shown = panel ?: previousPanel
    val visible = panel != null
    val motion = MaterialTheme.motionScheme
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    // Under a remote, focus moves into the panel as it opens and stays there until Back closes it.
    val contentFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(visible, remote) {
        if (visible && remote) focusAfterLayout(contentFocus, contentFocus)
    }
    Box(modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible,
            Modifier.matchParentSize(),
            enter = fadeIn(motion.fastEffectsSpec()),
            exit = fadeOut(motion.fastEffectsSpec()),
        ) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = .48f))
                    // A tap outside dismisses; the remote's focus stays in the panel, never on the scrim.
                    .focusProperties { canFocus = false }
                    .clickable(interactionSource = null, indication = null, onClick = onDismiss)
                    .semantics { contentDescription = "Dismiss player panel" },
            )
        }
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
            enter = slideInHorizontally(motion.defaultSpatialSpec()) { direction * it },
            exit = slideOutHorizontally(motion.fastSpatialSpec()) { direction * it },
        ) {
            PlayerPanelSurface(shown, visible, direction, onDismiss, contentFocus.takeIf { remote }) {
                when (shown) {
                    PlayerPanel.TRACKS -> MediaOptions(playback)

                    PlayerPanel.SETTINGS -> {
                        VideoSizeOptions(zoom, onZoom = onZoom)
                        SpeedOptions(playback)
                        if (!playback.trailer) IntroOptions(playback, intro)
                    }

                    PlayerPanel.CONNECT -> PhoneConnectPanel(onDismiss)
                }
            }
        }
    }
}

/** Under a remote ([focus] not null), the panel's content takes focus as a whole and keeps it while [visible]. */
private fun Modifier.remoteFocusTrap(focus: FocusRequester?, visible: Boolean): Modifier {
    if (focus == null) return this
    return focusRequester(focus).focusProperties { onExit = { if (visible) cancelFocusChange() } }.focusGroup()
}

/**
 * Same rubber-band physics as Prism's draggable bar: 1:1 up to [threshold], then asymptotically
 * approaches 2×[threshold] with exponential resistance.
 */
private fun dragGrowth(pull: Float, threshold: Float): Float {
    if (pull <= threshold || threshold <= 0f) return pull.coerceAtLeast(0f)
    return threshold + threshold * (1f - exp(-(pull - threshold) / (2f * threshold)))
}

private fun performThresholdHaptic(view: android.view.View, before: Float, after: Float, threshold: Float) {
    if (before < threshold && after >= threshold) {
        view.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) {
                HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            } else {
                HapticFeedbackConstants.CONTEXT_CLICK
            },
        )
    } else if (before >= threshold && after < threshold && Build.VERSION.SDK_INT >= 34) {
        view.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE)
    }
}

@Composable
private fun PlayerPanelSurface(
    panel: PlayerPanel,
    visible: Boolean,
    direction: Int,
    onDismiss: () -> Unit,
    remoteFocus: FocusRequester?,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val view = LocalView.current
    var width by remember { mutableFloatStateOf(1f) }
    var rawDrag by remember { mutableFloatStateOf(0f) }
    var settling by remember { mutableStateOf<Job?>(null) }
    androidx.compose.runtime.LaunchedEffect(visible) {
        if (visible) {
            settling?.cancel()
            rawDrag = 0f
        }
    }
    val dismissVelocity = with(density) { 650.dp.toPx() }
    val overscrollThreshold = with(density) { 44.dp.toPx() }
    val dismissThreshold = width * .28f
    val overscrollPx = if (rawDrag < 0f) dragGrowth(-rawDrag, overscrollThreshold) else 0f
    val dismissPx = rawDrag.coerceIn(0f, width)
    val overscrollDp = with(density) { overscrollPx.toDp() }
    val shape = RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp)
    val panelInsets = WindowInsets.safeDrawing.only(
        WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.End,
    )
    Surface(
        modifier = Modifier
            .fillMaxHeight()
            .widthIn(max = 400.dp + overscrollDp)
            .fillMaxWidth(.9f)
            .onSizeChanged { if (overscrollPx == 0f) width = it.width.toFloat().coerceAtLeast(1f) }
            .graphicsLayer { translationX = direction * dismissPx }
            .draggable(
                state = rememberDraggableState { delta ->
                    val before = rawDrag
                    rawDrag += direction * delta
                    performThresholdHaptic(view, before, rawDrag, dismissThreshold)
                },
                orientation = Orientation.Horizontal,
                onDragStarted = { settling?.cancel() },
                onDragStopped = { velocity ->
                    settling = coroutineContext[Job]
                    val dismiss = rawDrag > dismissThreshold || (velocity * direction > dismissVelocity && rawDrag > 0f)
                    if (dismiss) {
                        onDismiss()
                    } else {
                        animate(
                            initialValue = rawDrag,
                            targetValue = 0f,
                            animationSpec = spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow),
                        ) { value, _ -> rawDrag = value }
                    }
                },
            ).shadow(8.dp, shape, clip = false)
            .playerBackdrop(shape, Color(0xCC282828)),
        color = Color.Transparent,
        contentColor = playerInk,
        shape = shape,
    ) {
        Row(Modifier.fillMaxSize().windowInsetsPadding(panelInsets)) {
            Box(
                Modifier.fillMaxHeight().width(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.width(4.dp).height(36.dp).background(playerInk.copy(alpha = .42f), CircleShape))
            }
            Column(
                Modifier.weight(1f).fillMaxHeight().padding(start = 4.dp, end = 16.dp + overscrollDp, top = 16.dp),
            ) {
                Text(
                    panel.title,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                Column(
                    Modifier.weight(1f).remoteFocusTrap(remoteFocus, visible).verticalScroll(rememberScrollState())
                        .padding(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) { content() }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VideoSizeOptions(zoom: VideoZoom, onZoom: (VideoZoom) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Video size", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (mode in VideoZoom.entries) {
                ChoiceChip(mode.label, mode == zoom, onClick = { onZoom(mode) })
            }
        }
    }
}

@Composable
private fun MediaOptions(playback: PhonePlayback, modifier: Modifier = Modifier) {
    val player = playback.player
    val tracks = playback.tracks
    var selection by remember(tracks) { mutableStateOf(player.trackSelectionParameters) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((type, label) in listOf(C.TRACK_TYPE_TEXT to "Subtitles", C.TRACK_TYPE_AUDIO to "Audio")) {
            TrackOptions(
                label = label,
                groups = tracks.groups.filter { it.type == type },
                disabled = type in selection.disabledTrackTypes,
                override = selection.overrides.values.firstOrNull { it.type == type },
                canDisable = type == C.TRACK_TYPE_TEXT,
                onChoose = { track, off ->
                    selection = selection.buildUpon().clearOverridesOfType(type)
                        .setTrackTypeDisabled(type, off)
                        .apply { if (track != null) setOverrideForType(track) }
                        .build()
                    player.trackSelectionParameters = selection
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedOptions(playback: PhonePlayback, modifier: Modifier = Modifier) {
    val player = playback.player
    var speed by remember { mutableStateOf(player.playbackParameters.speed) }
    Column(modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Speed", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (rate in listOf(0.75f, 1f, 1.25f, 1.5f, 2f)) {
                ChoiceChip(if (rate == 1f) "Normal" else rate.toString() + "×", speed == rate, onClick = {
                    player.setPlaybackSpeed(rate)
                    speed = rate
                })
            }
        }
    }
}

@Composable
private fun IntroOptions(playback: PhonePlayback, intro: IntroInterval?, modifier: Modifier = Modifier) {
    Column(modifier.padding(top = 8.dp)) {
        val colors = ButtonDefaults.textButtonColors(
            contentColor = playerInk,
            disabledContentColor = playerInk.copy(alpha = .38f),
        )

        @Composable
        fun IntroButton(label: String, onClick: () -> Unit) {
            val interaction = remember { MutableInteractionSource() }
            TextButton(
                onClick = onClick,
                enabled = !playback.introSaving,
                colors = colors,
                interactionSource = interaction,
                modifier = Modifier.remoteFocusRing(interaction, ButtonDefaults.textShape),
            ) { Text(label) }
        }
        Text("Intro", style = MaterialTheme.typography.titleSmall)
        if (intro?.manual == false) Text("Timing from SkipDB", style = MaterialTheme.typography.bodySmall)
        playback.introMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        IntroButton(if (playback.introStart == null) "Mark start here" else "Move start here", playback::markIntroStart)
        if (playback.introStart != null) {
            Row {
                IntroButton("Mark end here", playback::markIntroEnd)
                IntroButton("Cancel", playback::cancelIntro)
            }
        }
        if (intro?.manual == true) IntroButton("Remove custom intro", playback::clearIntro)
    }
}

private data class TrackChoice(val group: Tracks.Group, val index: Int, val label: String)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackOptions(
    label: String,
    groups: List<Tracks.Group>,
    disabled: Boolean,
    override: TrackSelectionOverride?,
    canDisable: Boolean,
    onChoose: (TrackSelectionOverride?, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val choices = groups.flatMap { group ->
        (0 until group.length).filter(group::isTrackSupported).map { index ->
            TrackChoice(group, index, group.getTrackFormat(index).trackLabel())
        }
    }
    if (choices.isEmpty()) return
    Column(modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ChoiceChip("Automatic", override == null && !disabled, onClick = { onChoose(null, false) })
            if (canDisable) ChoiceChip("Off", disabled, onClick = { onChoose(null, true) })
            choices.forEachIndexed { index, choice ->
                val selected = !disabled && override?.mediaTrackGroup == choice.group.mediaTrackGroup &&
                    choice.index in override.trackIndices
                val duplicates = choices.count { it.label == choice.label }
                val name = if (duplicates > 1 || choice.label.isEmpty()) {
                    listOf(choice.label, "Track " + (index + 1)).filter(String::isNotEmpty).joinToString(" · ")
                } else {
                    choice.label
                }
                ChoiceChip(name, selected, onClick = {
                    onChoose(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index), false)
                })
            }
        }
    }
}

private fun Format.trackLabel(): String {
    val languageName = language?.takeUnless { it == "und" }?.let { Locale.forLanguageTag(it).displayLanguage }.orEmpty()
    val trackName = label?.takeUnless { it.matches(Regex("audio_\\d+")) }.orEmpty()
    return listOf(languageName, trackName).filter(String::isNotBlank).distinct().joinToString(" · ")
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = MaterialTheme.motionScheme
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val corner by animateDpAsState(
        targetValue = when {
            pressed -> 8.dp
            selected -> 24.dp
            else -> 12.dp
        },
        animationSpec = motion.fastSpatialSpec(),
        label = "choice-corner",
    )
    // Expressive width expansion on press/selection pushes neighboring buttons in the FlowRow smoothly.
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
        targetValue = if (selected) playerInk else Color.White.copy(alpha = 0.14f),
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
            .remoteFocusRing(interactionSource, RoundedCornerShape(corner + 3.dp), gap = 3.dp)
            .clip(shape)
            .background(container)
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
