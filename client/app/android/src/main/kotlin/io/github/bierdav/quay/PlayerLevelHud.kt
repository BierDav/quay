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
import androidx.compose.foundation.layout.BoxScope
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
import quay.ui.i18n.quayString
import quay.ui.player.playerBackdrop
import quay.ui.player.playerInk
import kotlin.math.abs

/**
 * The brightness or volume a swipe on the video sets ([level], null once it ends), as a slider at the side it is set
 * on, which a finger can drag too ([onChange], [onRelease]).
 */
@Composable
internal fun BoxScope.PlayerLevelHud(
    level: LevelFeedback?,
    onChange: (PlayerLevel, Float) -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var shown by remember { mutableStateOf(level) }
    SideEffect { if (level != null) shown = level }
    val current = shown ?: return
    LevelHud(
        current,
        visible = level != null,
        onChange = onChange,
        onRelease = onRelease,
        modifier = modifier.align(
            if (current.level == PlayerLevel.BRIGHTNESS) Alignment.CenterEnd else Alignment.CenterStart,
        ).padding(horizontal = 16.dp),
    )
}

@Composable
internal fun LevelHud(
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
    val label = quayString(level.level.label)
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
                contentDescription = label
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
