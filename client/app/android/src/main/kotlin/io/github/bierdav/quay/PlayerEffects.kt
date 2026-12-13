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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.abs
import kotlin.math.roundToInt

internal val playerShade = Color(0xE60B0B0D)
internal val playerInk = Color(0xFFFAF8F5)
internal val playerAccent = Color(0xFFFFCF8B)

internal sealed interface PlayerCue {
    data class Level(val value: LevelFeedback) : PlayerCue
    data class Seek(val millis: Long, val at: Long) : PlayerCue
    data class Zoom(val mode: VideoZoom, val at: Long) : PlayerCue
}

@Composable
internal fun PlayPauseButton(playing: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val progress by animateFloatAsState(if (playing) 1f else 0f, tween(190), label = "play-pause")
    val label = if (playing) "Pause" else "Play"
    IconButton(onClick = onToggle, modifier = modifier.size(78.dp).semantics { contentDescription = label }) {
        Canvas(Modifier.size(46.dp)) {
            drawPath(morphIcon(playLeft, pauseLeft, progress, size), playerInk)
            drawPath(morphIcon(playRight, pauseRight, progress, size), playerInk)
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
    modifier: Modifier = Modifier,
) {
    val direction = if (level.level == PlayerLevel.BRIGHTNESS) 1 else -1
    AnimatedVisibility(
        visible,
        modifier,
        enter = fadeIn(tween(110)) + slideInHorizontally(tween(180)) { direction * it / 2 },
        exit = fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { direction * it / 2 },
    ) {
        Column(
            modifier = Modifier.background(playerShade, RoundedCornerShape(24.dp)).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text((level.fraction * 100).roundToInt().toString() + "%", color = playerInk)
            VerticalLevelSlider(level, onChange)
            Icon(
                if (level.level ==
                    PlayerLevel.BRIGHTNESS
                ) {
                    Icons.Filled.BrightnessHigh
                } else {
                    Icons.AutoMirrored.Filled.VolumeUp
                },
                contentDescription = null,
                tint = playerAccent,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun VerticalLevelSlider(
    level: LevelFeedback,
    onChange: (PlayerLevel, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val report = rememberUpdatedState(onChange)
    val fraction by animateFloatAsState(level.fraction, tween(95), label = "player-level")
    Canvas(
        modifier.width(44.dp).height(104.dp)
            .semantics {
                contentDescription = level.level.label
                progressBarRangeInfo = ProgressBarRangeInfo(level.fraction, 0f..1f)
                setProgress {
                    report.value(level.level, it)
                    true
                }
            }.pointerInput(level.level) {
                detectTapGestures { report.value(level.level, 1f - it.y / size.height.coerceAtLeast(1)) }
            }.pointerInput(level.level) {
                detectVerticalDragGestures { change, _ ->
                    change.consume()
                    report.value(level.level, 1f - change.position.y / size.height.coerceAtLeast(1))
                }
            },
    ) {
        val width = 4.dp.toPx()
        val left = center.x - width / 2
        val top = size.height * (1f - fraction)
        val corner = CornerRadius(width / 2)
        drawRoundRect(playerInk.copy(alpha = .24f), Offset(left, 0f), Size(width, size.height), corner)
        drawRoundRect(playerAccent, Offset(left, top), Size(width, size.height - top), corner)
        drawCircle(playerAccent, 5.dp.toPx(), Offset(center.x, top))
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
                modifier = Modifier.background(playerShade, RoundedCornerShape(20.dp)).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(if (forwards) Icons.Filled.FastForward else Icons.Filled.FastRewind, null, tint = playerAccent)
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
            modifier = Modifier.padding(top = 72.dp).background(playerShade, CircleShape)
                .padding(horizontal = 18.dp, vertical = 7.dp),
            color = playerInk,
        )
    }
}
