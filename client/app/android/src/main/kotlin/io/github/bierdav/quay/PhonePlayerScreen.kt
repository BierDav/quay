package io.github.bierdav.quay

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val shade = Color(0xE60B0B0D)
private val ink = Color(0xFFFAF8F5)
private val tint = Color(0xFFFFCF8B)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun PhonePlayerScreen(
    playback: PhonePlayback,
    pip: Boolean,
    canUsePip: Boolean,
    close: () -> Unit,
    enterPip: () -> Unit,
    onVideoView: (View?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val player = playback.player
    val syncedIntro by playback.intro.collectAsStateWithLifecycle(null)
    val intro = playback.introOverride ?: syncedIntro?.takeUnless { it.manual && playback.ignoreSyncedManualIntro }
    val context = LocalContext.current as Activity
    val levels = remember(context) { PlayerLevels(context) }
    val ui = rememberPlayerClock(player)
    var showControls by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var lastTouch by remember { mutableLongStateOf(0) }
    var feedback by remember { mutableStateOf<LevelFeedback?>(null) }
    fun reveal() {
        showControls = true
        lastTouch++
    }

    LaunchedEffect(lastTouch, ui.playing, showSettings, pip) {
        if (ui.playing && !showSettings && !pip) {
            delay(3_200)
            showControls = false
        } else {
            showControls = true
        }
    }
    LaunchedEffect(feedback) {
        if (feedback != null) {
            delay(850)
            feedback = null
        }
    }
    LaunchedEffect(pip) {
        if (pip) {
            showSettings = false
            feedback = null
        }
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        VideoSurface(player, ui.playing, onVideoView, Modifier.fillMaxSize())
        if (!pip) {
            PlayerGestures(
                levels = levels,
                playing = ui.playing,
                toggleControls = { if (showControls) showControls = false else reveal() },
                seekBy = {
                    player.seekTo((player.currentPosition + it).coerceIn(0, ui.duration))
                    reveal()
                },
                feedback = { feedback = it },
                modifier = Modifier.matchParentSize(),
            )
            PlayerStatus(playback, Modifier.align(Alignment.Center))
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(160)),
                modifier = Modifier.matchParentSize(),
            ) {
                PlayerChrome(
                    playback,
                    ui,
                    canUsePip,
                    close,
                    enterPip,
                    { showSettings = true },
                    ::reveal,
                )
            }
            SkipIntro(
                interval = intro,
                clock = ui,
                skip = {
                    player.seekTo(it)
                    reveal()
                },
                modifier = Modifier.align(Alignment.BottomEnd).windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(end = 20.dp, bottom = if (showControls) 106.dp else 30.dp),
            )
            AnimatedVisibility(
                visible = feedback != null,
                modifier = Modifier.align(Alignment.Center).windowInsetsPadding(WindowInsets.safeDrawing),
                enter = fadeIn(tween(100)),
                exit = fadeOut(tween(170)),
            ) {
                feedback?.let { LevelIndicator(it) }
            }
            if (showSettings) {
                PlayerOptions(playback, intro, onDismiss = {
                    showSettings = false
                    reveal()
                })
            }
        }
    }
}

private data class PlayerClock(val position: Long = 0, val duration: Long = 0, val playing: Boolean = false)

@Composable
private fun rememberPlayerClock(player: Player): PlayerClock {
    var clock by remember(player) { mutableStateOf(PlayerClock()) }
    LaunchedEffect(player) {
        while (isActive) {
            clock = PlayerClock(player.currentPosition, player.duration.coerceAtLeast(0), player.isPlaying)
            delay(200)
        }
    }
    return clock
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun VideoSurface(
    player: Player,
    playing: Boolean,
    onVideoView: (View?) -> Unit,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        factory = { viewContext ->
            PlayerView(viewContext).apply {
                useController = false
                setShutterBackgroundColor(android.graphics.Color.BLACK)
                this.player = player
                onVideoView(videoSurfaceView)
            }
        },
        modifier = modifier,
        update = { it.keepScreenOn = playing },
        onRelease = {
            onVideoView(null)
            it.player = null
        },
    )
}

@Composable
private fun SkipIntro(
    interval: IntroInterval?,
    clock: PlayerClock,
    skip: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = interval != null && interval.contains(clock.position) && interval.endMs < clock.duration,
        modifier = modifier,
        enter = fadeIn() + slideInVertically { it / 3 },
        exit = fadeOut(tween(150)),
    ) {
        FilledTonalButton(onClick = { interval?.let { skip(it.endMs) } }) { Text("Skip intro") }
    }
}

@Composable
private fun PlayerChrome(
    playback: PhonePlayback,
    clock: PlayerClock,
    canUsePip: Boolean,
    close: () -> Unit,
    enterPip: () -> Unit,
    openSettings: () -> Unit,
    reveal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val player = playback.player
    Box(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(shade, Color.Transparent)))
                .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PlayerIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", close)
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        playback.title,
                        color = ink,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    playback.episode?.let {
                        Text(
                            it,
                            color = ink.copy(alpha = 0.78f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (canUsePip) {
                    PlayerIcon(
                        Icons.Filled.PictureInPictureAlt,
                        "Picture in picture",
                        enterPip,
                        enabled = playback.canEnterPip,
                    )
                }
            }
        }
        if (playback.error == null && !playback.loading) {
            Row(
                modifier = Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerIcon(Icons.Filled.Replay10, "Back 10 seconds", {
                    player.seekBack()
                    reveal()
                }, bubble = true)
                PlayerIcon(
                    if (clock.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    if (clock.playing) "Pause" else "Play",
                    {
                        if (clock.playing) {
                            player.pause()
                        } else {
                            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                            player.play()
                        }
                        reveal()
                    },
                    modifier = Modifier.size(66.dp),
                    bubble = true,
                )
                PlayerIcon(Icons.Filled.Forward10, "Forward 10 seconds", {
                    player.seekForward()
                    reveal()
                }, bubble = true)
            }
        }
        Row(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, shade)))
                .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Timeline(
                clock,
                seek = {
                    player.seekTo(it)
                    reveal()
                },
                onScrub = reveal,
                modifier = Modifier.weight(1f),
            )
            PlayerIcon(Icons.Filled.ClosedCaption, "Playback settings", openSettings)
        }
    }
}

@Composable
private fun Timeline(clock: PlayerClock, seek: (Long) -> Unit, onScrub: () -> Unit, modifier: Modifier = Modifier) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    val duration = clock.duration.toFloat()
    val shown = (scrub ?: clock.position.toFloat()).coerceIn(0f, duration)
    Column(modifier.padding(end = 8.dp)) {
        Slider(
            value = shown,
            onValueChange = {
                scrub = it
                onScrub()
            },
            onValueChangeFinished = {
                scrub?.let { seek(it.roundToLong()) }
                scrub = null
            },
            valueRange = 0f..duration.coerceAtLeast(1f),
            enabled = clock.duration > 0,
            colors = SliderDefaults.colors(thumbColor = tint, activeTrackColor = tint),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Seek" },
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(timestamp(shown.roundToLong()), color = ink, style = MaterialTheme.typography.labelSmall)
            Text(timestamp(clock.duration), color = ink, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun timestamp(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1_000
    val hours = seconds / 3_600
    val minutes = (seconds / 60 % 60).toString().padStart(2, '0')
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (hours > 0) "$hours:$minutes:$remainder" else "$minutes:$remainder"
}

@Composable
private fun PlayerIcon(
    icon: ImageVector,
    label: String,
    click: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    bubble: Boolean = false,
) {
    val style = if (bubble) modifier.background(shade, CircleShape) else modifier
    IconButton(onClick = click, modifier = style, enabled = enabled) {
        Icon(icon, contentDescription = label, tint = ink.copy(alpha = if (enabled) 1f else 0.45f))
    }
}

@Composable
private fun PlayerStatus(playback: PhonePlayback, modifier: Modifier = Modifier) {
    val error = playback.error
    when {
        error != null -> PlayerRetry(error, playback::load, modifier)
        playback.loading -> CircularProgressIndicator(modifier = modifier, color = tint)
    }
}

@Composable
private fun PlayerRetry(message: String, retry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.background(shade, MaterialTheme.shapes.large).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, color = ink)
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = retry) { Text("Retry") }
    }
}

@Composable
private fun PlayerGestures(
    levels: PlayerLevels,
    playing: Boolean,
    toggleControls: () -> Unit,
    seekBy: (Long) -> Unit,
    feedback: (LevelFeedback) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentToggle = androidx.compose.runtime.rememberUpdatedState(toggleControls)
    val currentSeek = androidx.compose.runtime.rememberUpdatedState(seekBy)
    val currentFeedback = androidx.compose.runtime.rememberUpdatedState(feedback)
    Box(
        modifier.semantics {
            onClick("Show or hide player controls") {
                toggleControls()
                true
            }
            customActions = listOf(
                CustomAccessibilityAction("Increase brightness") {
                    feedback(levels.adjust(true, .1f))
                    true
                },
                CustomAccessibilityAction("Decrease brightness") {
                    feedback(levels.adjust(true, -.1f))
                    true
                },
                CustomAccessibilityAction("Increase volume") {
                    feedback(levels.adjust(false, .1f))
                    true
                },
                CustomAccessibilityAction("Decrease volume") {
                    feedback(levels.adjust(false, -.1f))
                    true
                },
            )
        }.pointerInput(playing) {
            detectTapGestures(
                onTap = { currentToggle.value() },
                onDoubleTap = { currentSeek.value(if (it.x < size.width / 2f) -10_000 else 10_000) },
            )
        }.pointerInput(levels) {
            var brightness = false
            var start = 0f
            var amount = 0f
            detectVerticalDragGestures(
                onDragStart = {
                    brightness = it.x < size.width / 2f
                    start = levels.current(brightness)
                    amount = 0f
                },
            ) { change, delta ->
                change.consume()
                amount -= delta / (size.height.coerceAtLeast(1) * 0.7f)
                currentFeedback.value(levels.set(brightness, start + amount))
            }
        },
    )
}

private data class LevelFeedback(val brightness: Boolean, val portion: Float)

private class PlayerLevels(private val activity: Activity) {
    private val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioManager.STREAM_MUSIC
    private val maxVolume get() = audio.getStreamMaxVolume(stream).coerceAtLeast(1)

    fun current(brightness: Boolean): Float = if (brightness) {
        val windowBrightness = activity.window.attributes.screenBrightness
        if (windowBrightness >= 0f) {
            windowBrightness
        } else {
            Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
        }
    } else {
        audio.getStreamVolume(stream).toFloat() / maxVolume
    }

    fun adjust(brightness: Boolean, by: Float): LevelFeedback = set(brightness, current(brightness) + by)

    fun set(brightness: Boolean, fraction: Float): LevelFeedback {
        val value = fraction.coerceIn(if (brightness) 0.02f else 0f, 1f)
        if (brightness) {
            activity.window.attributes = activity.window.attributes.apply { screenBrightness = value }
        } else {
            val volume = (value * maxVolume).roundToInt()
            if (audio.getStreamVolume(stream) != volume) {
                runCatching { audio.setStreamVolume(stream, volume, 0) }
            }
        }
        return LevelFeedback(brightness, current(brightness))
    }
}

@Composable
private fun LevelIndicator(level: LevelFeedback, modifier: Modifier = Modifier) {
    val description = if (level.brightness) "Brightness" else "Volume"
    Row(
        modifier.background(shade, CircleShape).padding(horizontal = 18.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (level.brightness) Icons.Filled.BrightnessHigh else Icons.AutoMirrored.Filled.VolumeUp,
            contentDescription = description,
            tint = tint,
        )
        LinearProgressIndicator(
            progress = { level.portion },
            modifier = Modifier.size(width = 100.dp, height = 4.dp),
            color = tint,
        )
        Text(String.format(Locale.getDefault(), "%d%%", (level.portion * 100).roundToInt()), color = ink)
    }
}
