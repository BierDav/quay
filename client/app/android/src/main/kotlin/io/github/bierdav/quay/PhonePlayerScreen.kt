package io.github.bierdav.quay

import android.app.Activity
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.roundToLong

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
    val context = LocalContext.current as Activity
    val levels = remember(context) { PlayerLevels(context) }
    val clock = rememberPlayerClock(player)
    val overlay = remember(player) { PlayerOverlay(player) }
    var zoom by rememberSaveable { mutableStateOf(VideoZoom.FIT) }
    var showRemaining by rememberSaveable { mutableStateOf(false) }
    val intro = playback.introOverride ?: syncedIntro?.takeUnless { it.manual && playback.ignoreSyncedManualIntro }
    val safe = symmetricPlayerInsets()
    val gestureInsets = symmetricPlayerInsets(WindowInsets.safeDrawing.union(WindowInsets.mandatorySystemGestures))

    BackHandler(overlay.settings) { overlay.closeSettings() }
    PlayerOverlayEffects(overlay, clock.playing, pip)

    Box(
        modifier.fillMaxSize().clipToBounds().background(Color.Black)
            .playerPinch(enabled = !pip && !overlay.settings) {
                zoom = it
                overlay.cue = PlayerCue.Zoom(it, SystemClock.uptimeMillis())
            },
    ) {
        VideoSurface(
            player,
            clock,
            if (pip) VideoZoom.FIT else zoom,
            onVideoView,
            controlsVisible = !pip && overlay.controls && !overlay.settings,
            modifier = Modifier.fillMaxSize(),
        )
        if (!pip) {
            PlayerGestures(
                levels = levels,
                toggleControls = overlay::toggle,
                seekBy = overlay::seek,
                feedback = overlay::setLevel,
                modifier = Modifier.matchParentSize().padding(gestureInsets.padding),
            )
            PlayerStatus(playback, Modifier.align(Alignment.Center))
            PlayerChrome(
                playback,
                clock,
                overlay,
                canUsePip,
                close,
                enterPip,
                showRemaining = showRemaining,
                toggleTime = { showRemaining = !showRemaining },
                modifier = Modifier.matchParentSize(),
            )
            SkipIntro(
                interval = intro,
                clock = clock,
                skip = {
                    player.seekTo(it)
                    overlay.reveal()
                },
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = safe.side + 20.dp, bottom = safe.bottom + 106.dp),
            )
            PlayerFeedback(overlay.cue, { target, value -> overlay.setLevel(levels.set(target, value)) })
            PlayerOptionsDrawer(
                visible = overlay.settings,
                playback = playback,
                intro = intro,
                zoom = zoom,
                onZoom = { zoom = it },
                onDismiss = overlay::closeSettings,
                modifier = Modifier.matchParentSize(),
            )
        }
    }
}

private class PlayerOverlay(private val player: Player) {
    var controls by mutableStateOf(true)
    var settings by mutableStateOf(false)
    var touch by mutableLongStateOf(0)
    var cue by mutableStateOf<PlayerCue?>(null)

    fun reveal() {
        controls = true
        touch++
    }

    fun toggle() {
        if (controls) controls = false else reveal()
    }

    fun closeSettings() {
        settings = false
        reveal()
    }

    fun setLevel(feedback: LevelFeedback?) {
        cue = feedback?.let { PlayerCue.Level(it) }
        touch++
    }

    fun seek(by: Long) {
        val duration = player.duration
        if (duration <= 0) return
        val next = (player.currentPosition + by).coerceIn(0, duration)
        player.seekTo(next)
        val now = SystemClock.uptimeMillis()
        val previous = cue as? PlayerCue.Seek
        val repeat = previous?.takeIf { now - it.at < 650 && (it.millis > 0) == (by > 0) }
        cue = PlayerCue.Seek((repeat?.millis ?: 0) + by, now)
        touch++
    }
}

@Composable
private fun PlayerOverlayEffects(overlay: PlayerOverlay, playing: Boolean, pip: Boolean) {
    LaunchedEffect(overlay.touch, playing, overlay.settings, pip) {
        if (playing && !overlay.settings && !pip) {
            delay(3_200)
            overlay.controls = false
        } else {
            overlay.controls = true
        }
    }
    LaunchedEffect(overlay.cue) {
        val cue = overlay.cue
        if (cue != null) {
            delay(if (cue is PlayerCue.Level) 1_600 else 960)
            overlay.cue = null
        }
    }
    LaunchedEffect(pip) {
        if (pip) {
            overlay.settings = false
            overlay.cue = null
        }
    }
}

private data class PlayerClock(
    val position: Long = 0,
    val duration: Long = 0,
    val playing: Boolean = false,
    val videoSize: VideoSize = VideoSize.UNKNOWN,
)

@Composable
private fun rememberPlayerClock(player: Player): PlayerClock {
    var clock by remember(player) { mutableStateOf(PlayerClock()) }
    LaunchedEffect(player) {
        while (isActive) {
            clock =
                PlayerClock(
                    player.currentPosition,
                    player.duration.coerceAtLeast(0),
                    player.isPlaying,
                    player.videoSize,
                )
            delay(160)
        }
    }
    return clock
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun VideoSurface(
    player: Player,
    clock: PlayerClock,
    zoom: VideoZoom,
    onVideoView: (View?) -> Unit,
    controlsVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val scale by animateFloatAsState(zoom.scale(viewport, clock.videoSize), tween(260), label = "video-zoom")
    val safe = symmetricPlayerInsets()
    val density = LocalDensity.current
    AndroidView(
        factory = { context ->
            (LayoutInflater.from(context).inflate(R.layout.phone_player_surface, null) as PlayerView).apply {
                clipChildren = false
                clipToPadding = false
                setShutterBackgroundColor(android.graphics.Color.BLACK)
                this.player = player
                var ancestor = videoSurfaceView?.parent
                while (ancestor is ViewGroup && ancestor !== this) {
                    ancestor.clipChildren = false
                    ancestor.clipToPadding = false
                    ancestor = ancestor.parent
                }
                onVideoView(videoSurfaceView)
            }
        },
        modifier = modifier.onSizeChanged { viewport = it },
        update = {
            it.keepScreenOn = clock.playing
            it.videoSurfaceView?.apply {
                if (scaleX != scale) {
                    scaleX = scale
                    scaleY = scale
                    onVideoView(this)
                }
            }
            it.subtitleView?.setPadding(
                with(density) { safe.side.roundToPx() },
                with(density) { safe.top.roundToPx() },
                with(density) { safe.side.roundToPx() },
                with(density) { (safe.bottom + if (controlsVisible) 102.dp else 0.dp).roundToPx() },
            )
        },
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
        enter = fadeIn(tween(160)) + slideInVertically { it / 3 },
        exit = fadeOut(tween(180)),
    ) {
        FilledTonalButton(onClick = { interval?.let { skip(it.endMs) } }) { Text("Skip intro") }
    }
}

@Composable
private fun PlayerChrome(
    playback: PhonePlayback,
    clock: PlayerClock,
    overlay: PlayerOverlay,
    canUsePip: Boolean,
    close: () -> Unit,
    enterPip: () -> Unit,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val player = playback.player
    val safe = symmetricPlayerInsets()
    AnimatedVisibility(
        visible = overlay.controls && !overlay.settings,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(220)),
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxSize()) {
            PlayerTopBar(
                playback,
                canUsePip,
                close,
                enterPip,
                openSettings = { overlay.settings = true },
                modifier = Modifier.align(Alignment.TopCenter),
            )
            if (playback.error == null && !playback.loading) {
                PlayPauseButton(
                    clock.playing,
                    onToggle = {
                        if (clock.playing) {
                            player.pause()
                        } else {
                            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                            player.play()
                        }
                        overlay.reveal()
                    },
                    modifier = Modifier.align(Alignment.Center),
                )
            }
            Timeline(
                clock,
                showRemaining = showRemaining,
                toggleTime = {
                    toggleTime()
                    overlay.reveal()
                },
                seek = {
                    player.seekTo(it)
                    overlay.reveal()
                },
                onScrub = overlay::reveal,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, playerShade)))
                    .padding(
                        start = safe.side + 20.dp,
                        end = safe.side + 20.dp,
                        top = 10.dp,
                        bottom =
                        safe.bottom + 24.dp,
                    ),
            )
        }
    }
}

@Composable
private fun PlayerTopBar(
    playback: PhonePlayback,
    canUsePip: Boolean,
    close: () -> Unit,
    enterPip: () -> Unit,
    openSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val safe = symmetricPlayerInsets()
    Row(
        modifier = modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(playerShade, Color.Transparent)))
            .padding(start = safe.side + 16.dp, end = safe.side + 16.dp, top = safe.top + 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayerIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", close)
        Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
            Text(
                playback.title,
                color = playerInk,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            playback.episode?.let {
                Text(
                    it,
                    color = playerInk.copy(alpha = 0.78f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (canUsePip) {
            PlayerIcon(Icons.Filled.PictureInPictureAlt, "Picture in picture", enterPip, enabled = playback.canEnterPip)
        }
        PlayerIcon(Icons.Filled.ClosedCaption, "Audio and subtitles", openSettings)
    }
}

@Composable
private fun Timeline(
    clock: PlayerClock,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    seek: (Long) -> Unit,
    onScrub: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    val duration = clock.duration.toFloat()
    val shown = (scrub ?: clock.position.toFloat()).coerceIn(0f, duration)
    Column(modifier) {
        TimePill(shown.roundToLong(), clock.duration, showRemaining, toggleTime)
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
            colors = SliderDefaults.colors(thumbColor = playerAccent, activeTrackColor = playerAccent),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Seek" },
        )
    }
}

@Composable
private fun TimePill(
    position: Long,
    duration: Long,
    remaining: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onToggle,
        modifier = modifier,
        color = playerShade,
        contentColor = playerInk,
        shape = CircleShape,
    ) {
        AnimatedContent(
            targetState = remaining,
            transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(130)) },
            label = "playback-time",
        ) { showRemaining ->
            val seconds = if (showRemaining) "−" + timestamp(duration - position + 999) else timestamp(position)
            Text(
                text = seconds + " / " + timestamp(duration),
                modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                style = MaterialTheme.typography.labelMedium,
            )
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
) {
    IconButton(onClick = click, modifier = modifier, enabled = enabled) {
        Icon(icon, contentDescription = label, tint = playerInk.copy(alpha = if (enabled) 1f else 0.45f))
    }
}

@Composable
private fun PlayerStatus(playback: PhonePlayback, modifier: Modifier = Modifier) {
    val error = playback.error
    when {
        error != null -> PlayerRetry(error, playback::load, modifier)
        playback.loading -> CircularProgressIndicator(modifier = modifier, color = playerAccent)
    }
}

@Composable
private fun PlayerRetry(message: String, retry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.background(playerShade, MaterialTheme.shapes.large).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, color = playerInk)
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = retry) { Text("Retry") }
    }
}
