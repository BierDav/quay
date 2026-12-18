package io.github.bierdav.quay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.abs

internal val playerShade = Color(0xD9232323)
internal val playerInk = Color(0xFFF7F7F7)
internal val playerControlBackground = Color(0x80202020)

internal sealed interface PlayerCue {
    data class Level(val value: LevelFeedback) : PlayerCue
    data class Seek(val millis: Long, val at: Long) : PlayerCue
    data class Zoom(val mode: VideoZoom, val at: Long) : PlayerCue
}

@Composable
internal fun PlayPauseButton(playing: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val progress by animateFloatAsState(
        if (playing) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "play-pause",
    )
    val label = if (playing) "Pause" else "Play"
    val interaction = remember { MutableInteractionSource() }
    // Under a remote, the focused button turns light, to be seen from the couch.
    val focused = LocalPlayerRemote.current && interaction.collectIsFocusedAsState().value
    val ink = if (focused) Color.Black else playerInk
    IconButton(
        onClick = onToggle,
        modifier = modifier.size(72.dp)
            .then(if (focused) Modifier.background(playerInk, CircleShape) else Modifier.playerBackdrop(CircleShape))
            .semantics { contentDescription = label },
        interactionSource = interaction,
    ) {
        Canvas(Modifier.size(38.dp)) {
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

@Composable
internal fun PlayerFeedback(
    cue: PlayerCue?,
    onLevelChange: (PlayerLevel, Float) -> Unit,
    onLevelRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var previous by remember { mutableStateOf<PlayerCue?>(null) }
    SideEffect { if (cue != null) previous = cue }
    Box(modifier.fillMaxSize().padding(symmetricPlayerInsets().padding)) {
        when (val shown = cue ?: previous) {
            is PlayerCue.Level -> LevelHud(
                shown.value,
                visible = cue is PlayerCue.Level,
                onChange = onLevelChange,
                onRelease = onLevelRelease,
                modifier = Modifier.align(
                    if (shown.value.level == PlayerLevel.BRIGHTNESS) Alignment.CenterEnd else Alignment.CenterStart,
                ).padding(horizontal = 16.dp),
            )

            is PlayerCue.Seek -> SeekHud(shown, cue is PlayerCue.Seek, Modifier.fillMaxSize())

            is PlayerCue.Zoom -> ZoomHud(shown.mode, cue is PlayerCue.Zoom, Modifier.align(Alignment.TopCenter))

            null -> Unit
        }
    }
}

@Composable
private fun LevelHud(
    level: LevelFeedback,
    visible: Boolean,
    onChange: (PlayerLevel, Float) -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val direction = if (level.level == PlayerLevel.BRIGHTNESS) 1 else -1
    AnimatedVisibility(
        visible,
        modifier,
        enter = fadeIn(motion.fastEffectsSpec()) + slideInHorizontally(motion.fastSpatialSpec()) { direction * it / 3 },
        exit = fadeOut(motion.fastEffectsSpec()) + slideOutHorizontally(motion.fastSpatialSpec()) {
            direction * it / 3
        },
    ) {
        VerticalLevelSlider(level, onChange, onRelease)
    }
}

@Composable
private fun VerticalLevelSlider(
    level: LevelFeedback,
    onChange: (PlayerLevel, Float) -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val report = rememberUpdatedState(onChange)
    val release = rememberUpdatedState(onRelease)
    val haptics = rememberLevelHaptics()
    val brightness = level.level == PlayerLevel.BRIGHTNESS
    val icon = if (brightness) Icons.Rounded.BrightnessHigh else Icons.AutoMirrored.Rounded.VolumeUp
    val iconMotion by animateFloatAsState(
        level.fraction,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "level-icon",
    )
    Box(
        modifier.width(52.dp).height(148.dp).playerBackdrop(CircleShape)
            .semantics {
                contentDescription = level.level.label
                progressBarRangeInfo = ProgressBarRangeInfo(level.fraction, 0f..1f)
                setProgress {
                    report.value(level.level, it)
                    true
                }
            }.pointerInput(level.level, haptics) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    val height = size.height.coerceAtLeast(1)
                    val ticks = haptics.gesture()
                    val velocity = VelocityTracker()
                    velocity.addPosition(down.uptimeMillis, down.position)
                    fun update(y: Float) {
                        val fraction = (1f - y / height).coerceIn(0f, 1f)
                        report.value(level.level, fraction)
                        ticks.update(fraction, velocity.calculateVelocity().y)
                    }
                    try {
                        update(down.position.y)
                        do {
                            val change = awaitPointerEvent().changes.singleOrNull { it.id == down.id }
                                ?.takeUnless { it.isConsumed } ?: return@awaitEachGesture
                            velocity.addPosition(change.uptimeMillis, change.position)
                            if (change.position.y != change.previousPosition.y) update(change.position.y)
                            change.consume()
                        } while (change.pressed)
                    } finally {
                        release.value()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.matchParentSize()) {
            val surface = size.height * (1f - level.fraction)
            drawRect(Color.White, Offset(0f, surface), Size(size.width, size.height - surface))
        }
        val iconSize = 26.dp
        for (filled in listOf(false, true)) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (filled) Color(0xFF202020) else Color.White,
                modifier = Modifier.size(iconSize).drawWithContent {
                    val sliderHeight = 148.dp.toPx()
                    val surface = sliderHeight * (.5f - level.fraction) + center.y
                    val boundary = surface.coerceIn(0f, size.height)
                    val top = if (filled) boundary else 0f
                    val bottom = if (filled) size.height else boundary
                    clipRect(top = top, bottom = bottom) {
                        rotate(if (brightness) iconMotion * 45f else 0f) {
                            scale(if (brightness) .72f + .28f * iconMotion else 1f) {
                                this@drawWithContent.drawContent()
                            }
                        }
                    }
                },
            )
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
                .padding(horizontal = 34.dp),
            enter = fadeIn(tween(120)) + scaleIn(initialScale = .85f),
            exit = fadeOut(tween(190)) + scaleOut(targetScale = .93f),
        ) {
            Column(
                modifier = Modifier.playerBackdrop(RoundedCornerShape(20.dp), playerShade).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(if (forwards) Icons.Rounded.FastForward else Icons.Rounded.FastRewind, null, tint = playerInk)
                Text(
                    (if (forwards) "+" else "−") + (abs(seek.millis) / 1_000) + " s",
                    color = playerInk,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun ZoomHud(mode: VideoZoom, visible: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible, modifier, enter = fadeIn(tween(150)), exit = fadeOut(tween(200))) {
        Text(
            text = mode.label,
            modifier = Modifier.padding(top = 72.dp).playerBackdrop(CircleShape, playerShade)
                .padding(horizontal = 18.dp, vertical = 7.dp),
            color = playerInk,
        )
    }
}
