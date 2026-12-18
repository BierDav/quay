package io.github.bierdav.quay

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import quay.ui.shared.tv.TvSeek
import kotlin.math.roundToInt

/**
 * The seek bar. A keyboard's left and right seek by a hundredth of the video at once; under a TV remote ([remote])
 * they move the thumb and the video follows once the remote rests, and OK seeks there at once or, with the thumb
 * on the playhead, plays or pauses ([onPress]).
 */
@Composable
internal fun PlayerSeeker(
    playback: PhonePlayback,
    onScrub: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    remote: TvSeek? = null,
    onPress: () -> Unit = {},
    timeLabel: @Composable (Float) -> Unit,
) {
    val scrubbing = rememberUpdatedState(onScrub)
    val haptics = LocalHapticFeedback.current
    var position by remember(playback) { mutableFloatStateOf(0f) }
    var buffered by remember(playback) { mutableFloatStateOf(0f) }
    var drag by remember { mutableStateOf<Float?>(null) }
    var focused by remember { mutableStateOf(false) }
    val remoteFraction = remote?.pendingFraction(playback.player.duration)
    val shown = { drag ?: remoteFraction ?: playback.pendingSeekFraction ?: position }
    fun seek(fraction: Float) {
        val target = fraction.coerceIn(0f, 1f)
        position = target
        playback.seekToFraction(target)
    }
    LaunchedEffect(playback) {
        val player = playback.player
        while (isActive) {
            withFrameNanos {
                val duration = player.duration
                if (duration > 0) {
                    position = (player.currentPosition.toDouble() / duration).toFloat().coerceIn(0f, 1f)
                    buffered = (player.bufferedPosition.toDouble() / duration).toFloat().coerceIn(0f, 1f)
                }
            }
        }
    }
    val displayedFraction = shown()
    timeLabel(displayedFraction)
    Canvas(
        modifier.fillMaxWidth().height(64.dp)
            .onFocusChanged {
                // Leaving the seeker with the thumb moved seeks there.
                if (focused && !it.isFocused) remote?.commit()
                focused = it.isFocused
            }
            .onKeyEvent { event ->
                if (remote !=
                    null
                ) {
                    remoteSeekKey(event, remote, onPress)
                } else {
                    keyboardSeekKey(event) { seek(shown() + it) }
                }
            }.focusable()
            .semantics {
                contentDescription = "Seek"
                progressBarRangeInfo = ProgressBarRangeInfo(displayedFraction, 0f..1f)
                setProgress {
                    seek(it)
                    true
                }
            }.pointerInput(playback, haptics) {
                awaitEachGesture {
                    try {
                        trackSeekGesture(haptics) { value ->
                            if (drag == null) scrubbing.value(true)
                            drag = value
                        }?.let(::seek)
                    } finally {
                        if (drag != null) {
                            drag = null
                            scrubbing.value(false)
                        }
                    }
                }
            },
    ) {
        drawSeeker(
            displayedFraction,
            buffered,
            expanded = drag != null || focused,
            remoteFocus =
            focused && remote != null,
        )
    }
}

/** Where the remote has moved the thumb, as a share of a video of [durationMs]. */
private fun TvSeek.pendingFraction(durationMs: Long): Float? {
    val target = pendingMs ?: return null
    return if (durationMs > 0) (target.toDouble() / durationMs).toFloat() else null
}

/** A keyboard's left and right seek by a hundredth of the video at once. */
private fun keyboardSeekKey(event: KeyEvent, seekBy: (Float) -> Unit): Boolean {
    val step = when (event.key) {
        Key.DirectionLeft -> -.01f
        Key.DirectionRight -> .01f
        else -> return false
    }
    if (event.type == KeyEventType.KeyDown) seekBy(step)
    return true
}

private fun remoteSeekKey(event: KeyEvent, remote: TvSeek, onPress: () -> Unit): Boolean {
    val key = event.key
    val ok = key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter
    if (key != Key.DirectionLeft && key != Key.DirectionRight && !ok) return false
    if (event.type != KeyEventType.KeyDown) return true
    when {
        !ok -> remote.step(forward = key == Key.DirectionRight, now = SystemClock.uptimeMillis())
        remote.pendingMs != null -> remote.commit()
        else -> onPress()
    }
    return true
}

/** [remoteFocus]: a remote's focus is on it, which shows from the couch as a thicker track and a ringed thumb. */
private fun DrawScope.drawSeeker(fraction: Float, bufferedFraction: Float, expanded: Boolean, remoteFocus: Boolean) {
    val inset = 10.dp.toPx()
    val left = Offset(inset, center.y)
    val right = Offset(size.width - inset, center.y)
    val span = right.x - left.x
    val buffered = Offset(left.x + span * bufferedFraction.coerceAtLeast(fraction), center.y)
    val thumb = Offset(left.x + span * fraction, center.y)
    val trackWidth = (if (remoteFocus) 8.dp else 4.dp).toPx()
    drawLine(playerInk.copy(alpha = .28f), left, right, trackWidth, StrokeCap.Round)
    if (buffered.x > left.x) drawLine(playerInk.copy(alpha = .54f), left, buffered, trackWidth, StrokeCap.Round)
    if (thumb.x > left.x) drawLine(playerInk, left, thumb, trackWidth, StrokeCap.Round)
    if (remoteFocus) drawCircle(playerInk.copy(alpha = .35f), 18.dp.toPx(), thumb)
    drawCircle(playerInk, if (expanded) inset else 8.dp.toPx(), thumb)
}

private suspend fun AwaitPointerEventScope.trackSeekGesture(
    haptics: HapticFeedback,
    onPreview: (Float) -> Unit,
): Float? {
    val down = awaitFirstDown()
    down.consume()
    val inset = 10.dp.toPx()
    val span = (size.width - 2 * inset).coerceAtLeast(1f)
    val ticks = PlayerHapticTicks(haptics, steps = 50)
    fun update(x: Float): Float {
        val value = ((x - inset) / span).coerceIn(0f, 1f)
        onPreview(value)
        ticks.update(value)
        return value
    }
    var value = update(down.position.x)
    do {
        val change = awaitPointerEvent().changes.singleOrNull { it.id == down.id }
            ?.takeUnless { it.isConsumed } ?: return null
        if (change.position.x != change.previousPosition.x) value = update(change.position.x)
        change.consume()
    } while (change.pressed)
    return value
}

internal class PlayerHapticTicks(private val feedback: HapticFeedback, private val steps: Int) {
    private var segment: Int? = null
    private var lastTick = 0L

    fun update(fraction: Float) {
        val next = (fraction * steps).roundToInt()
        val now = SystemClock.uptimeMillis()
        if (next != segment && now - lastTick >= 35) {
            feedback.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
            segment = next
            lastTick = now
        }
    }
}
