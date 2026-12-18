package io.github.bierdav.quay

import android.app.Activity
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import quay.player.PlaybackPhase
import quay.player.PlaybackStatus
import quay.ui.shared.NextEpisodeButtons
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.rememberNextEpisode
import quay.ui.shared.rememberOutroStartMs
import quay.ui.shared.tv.TV_SEEK_SETTLE_MS
import quay.ui.shared.tv.TvSeek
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
    keys: Flow<PlayerKey> = emptyFlow(),
    tv: Boolean = false,
    /** Opens the next episode, offered in a show's credits; without it the player offers none. */
    playNext: ((PlaybackRequest) -> Unit)? = null,
) {
    val player = playback.player
    val syncedIntro by playback.intro.collectAsStateWithLifecycle(null)
    val clock = rememberPlayerClock(playback)
    val next = rememberPhoneNextEpisode(playback, clock, playNext)
    val context = LocalActivity.current as Activity
    val levels = remember(context) { PlayerLevels(context) }
    LaunchedEffect(levels) { levels.applyVolumeChanges() }
    val overlay = remember(playback, tv) { PlayerOverlay(playback, tv) }
    var zoom by rememberSaveable { mutableStateOf(VideoZoom.FIT) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val displayInsets = if (pip) VideoDisplayInsets.Zero else videoDisplayInsetsPx()
    val zoomMotion = rememberZoomMotion(zoom.scale(viewport, clock.videoSize, displayInsets), pip)
    val videoTranslationX by animateFloatAsState(
        targetValue = if (pip || zoomMotion.pinching) 0f else zoom.translationX(displayInsets),
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "video-translation-x",
    )
    var showRemaining by rememberSaveable { mutableStateOf(false) }
    val intro = playback.introOverride ?: syncedIntro?.takeUnless { it.manual && playback.ignoreSyncedManualIntro }
    val safe = symmetricPlayerInsets()
    val gestureInsets = symmetricPlayerInsets(WindowInsets.safeDrawing.union(WindowInsets.mandatorySystemGestures))
    val haze = rememberHazeState()
    val videoModifier = if (pip) Modifier else Modifier.hazeSource(haze)

    BackHandler(overlay.settings) { overlay.closeSettings() }
    LaunchedEffect(overlay, keys) { keys.collect(overlay::onKey) }
    PlayerOverlayEffects(overlay, clock.playing, pip)
    if (tv) PlayerRemoteEffects(overlay, clock.status.showsPause, pip)

    val modeScales = remember(viewport, clock.videoSize, displayInsets) {
        VideoZoom.entries.map { it to it.scale(viewport, clock.videoSize, displayInsets) }
    }
    Box(
        modifier.fillMaxSize().clipToBounds().background(Color.Black)
            .remoteKeepsControlsUp(overlay)
            .playerPinch(
                enabled = !pip && !overlay.settings,
                selectedZoom = zoom,
                modeScales = modeScales,
                onPreview = { liveScale -> zoomMotion.preview(liveScale) },
                onRelease = { mode ->
                    zoomMotion.release()
                    mode?.let {
                        zoom = it
                        overlay.cue = PlayerCue.Zoom(it, SystemClock.uptimeMillis())
                    }
                },
            ),
    ) {
        VideoSurface(
            player,
            clock,
            if (pip) 1f else zoomMotion.scale,
            videoTranslationX,
            onVideoView,
            ambientGlowEnabled = shouldShowAmbientGlow(pip, zoom, playback),
            controlsVisible = !pip && overlay.fullControls,
            onViewportSize = { viewport = it },
            modifier = Modifier.fillMaxSize().then(videoModifier),
        )
        if (!pip) CastingLabel(playback, Modifier.align(Alignment.Center))
        if (!pip) {
            CompositionLocalProvider(LocalPlayerRemote provides tv) {
                PlayerOverlayLayer(
                    haze = haze,
                    playback = playback,
                    clock = clock,
                    overlay = overlay,
                    levels = levels,
                    intro = intro,
                    zoom = zoom,
                    onZoom = { zoom = it },
                    canUsePip = canUsePip,
                    close = close,
                    enterPip = enterPip,
                    showRemaining = showRemaining,
                    toggleTime = { showRemaining = !showRemaining },
                    safe = safe,
                    gestureInsets = gestureInsets,
                )
            }
            PhoneNextEpisode(next, overlay.fullControls, safe, Modifier.align(Alignment.BottomEnd))
        }
    }
}

/**
 * The next episode in [playback]'s credits ([rememberNextEpisode]), counting down while it plays (in picture in
 * picture too); its player starts loading ahead of the credits ([PhonePlayback.preload]). None while it casts: the
 * Cast device has the remote's controls, and the next episode is started from them. Where playback stands comes
 * from the screen's [clock]: the player's own position is not state Compose can watch.
 */
@Composable
private fun rememberPhoneNextEpisode(
    playback: PhonePlayback,
    clock: PlayerClock,
    playNext: ((PlaybackRequest) -> Unit)?,
): NextEpisodeState {
    val store = playback.store
    val slot = playback.slot
    val request = remember(playback) {
        PlaybackRequest(slot.titleId, slot.episodeId, slot.videoId, playback.title, playback.episode, slot.trailer)
    }
    val sampled by rememberUpdatedState(clock)
    val next = rememberNextEpisode(
        store = store,
        request = request,
        outroStartMs = rememberOutroStartMs(store, slot.videoId),
        positionMs = { sampled.position },
        durationMs = { sampled.duration },
        counting = clock.playing || clock.status.phase == PlaybackPhase.ENDED,
        enabled = playNext != null && !playback.isCasting,
    ) { following ->
        // Left from its credits, the episode counts as watched, however early they start.
        playback.finish()
        playNext?.invoke(following)
    }
    LaunchedEffect(next) {
        snapshotFlow { next.preload }.collect { preload ->
            val following = next.next
            if (preload && following?.episodeId != null) {
                playback.preload(
                    slot.copy(
                        titleId = following.titleId,
                        episodeId = following.episodeId,
                        videoId = following.videoId,
                    ),
                    following.title,
                    following.subtitle,
                )
            }
        }
    }
    return next
}

/** [next]'s buttons in the bottom corner, above the timeline while the [controls] show. */
@Composable
private fun PhoneNextEpisode(
    next: NextEpisodeState,
    controls: Boolean,
    safe: PlayerInsets,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = next.visible,
        modifier = modifier.padding(end = safe.side + 20.dp, bottom = safe.bottom + if (controls) 106.dp else 24.dp),
        enter = fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.fastSpatialSpec()) { it / 3 },
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        NextEpisodeButtons(
            next,
            container = Color.Transparent,
            fill = playerInk.copy(alpha = NEXT_FILL_ALPHA),
            ink = playerInk,
            glass = { playerBackdrop(CircleShape, playerShade) },
        )
    }
}

private const val NEXT_FILL_ALPHA = 0.32f

@Composable
private fun androidx.compose.foundation.layout.BoxScope.PlayerOverlayLayer(
    haze: dev.chrisbanes.haze.HazeState,
    playback: PhonePlayback,
    clock: PlayerClock,
    overlay: PlayerOverlay,
    levels: PlayerLevels,
    intro: IntroInterval?,
    zoom: VideoZoom,
    onZoom: (VideoZoom) -> Unit,
    canUsePip: Boolean,
    close: () -> Unit,
    enterPip: () -> Unit,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    safe: PlayerInsets,
    gestureInsets: PlayerInsets,
) {
    val tv = LocalPlayerRemote.current
    val skipShown = overlay.fullControls && intro?.contains(clock.position) == true && intro.endMs < clock.duration
    CompositionLocalProvider(LocalPlayerBackdrop provides haze) {
        if (tv) {
            RemoteVideoTarget(
                focus = overlay.focus,
                controlsShown = overlay.fullControls || overlay.settings,
                onOk = playback::togglePlay,
                showControls = overlay::showControls,
                modifier = Modifier.matchParentSize(),
            )
        }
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
            toggleTime = toggleTime,
            skipShown = skipShown,
            modifier = Modifier.matchParentSize(),
        )
        SkipIntro(
            visible = skipShown,
            focus = overlay.focus.takeIf { overlay.tv },
            interval = intro,
            skip = {
                playback.player.seekTo(it)
                overlay.reveal()
            },
            modifier = Modifier.align(Alignment.BottomEnd)
                .padding(end = safe.side + 20.dp, bottom = safe.bottom + 106.dp),
        )
        PlayerFeedback(
            overlay.cue,
            onLevelChange = { target, value -> overlay.setLevel(levels.set(target, value)) },
            onLevelRelease = { overlay.setLevel(null) },
        )
        PlayerOptionsDrawer(
            panel = overlay.panel,
            remote = tv,
            playback = playback,
            intro = intro,
            zoom = zoom,
            onZoom = onZoom,
            onDismiss = overlay::closeSettings,
            modifier = Modifier.matchParentSize(),
        )
    }
}

private fun shouldShowAmbientGlow(pip: Boolean, zoom: VideoZoom, playback: PhonePlayback): Boolean =
    !pip && zoom != VideoZoom.SCREEN && !playback.loading && playback.error == null

@Composable
private fun rememberZoomMotion(targetScale: Float, pip: Boolean): ZoomMotion {
    val motion = remember { ZoomMotion() }
    val settleSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    LaunchedEffect(targetScale, motion.pinching, pip) {
        if (pip) {
            motion.reset()
        } else if (!motion.pinching) {
            motion.settle(targetScale, settleSpec)
        }
    }
    return motion
}

private class ZoomMotion {
    private val settled = Animatable(1f)
    private var preview by mutableStateOf<Float?>(null)
    val pinching get() = preview != null
    val scale get() = preview ?: settled.value

    fun preview(liveScale: Float) {
        preview = liveScale
    }

    fun release() {
        preview = null
    }

    suspend fun reset() {
        release()
        settled.snapTo(1f)
    }

    suspend fun settle(target: Float, spec: FiniteAnimationSpec<Float>) {
        settled.snapTo(scale)
        preview = null
        settled.animateTo(target, spec)
    }
}

private class PlayerOverlay(private val playback: PhonePlayback, val tv: Boolean) {
    private val player: Player get() = playback.player
    var scrubbing by mutableStateOf(false)
    var controls by mutableStateOf(true)
    var startedWithTitleOnly by mutableStateOf(true)
        private set
    var panel by mutableStateOf<PlayerPanel?>(null)
    val settings get() = panel != null
    val fullControls get() = controls && !settings && !startedWithTitleOnly
    var touch by mutableLongStateOf(0)
    var cue by mutableStateOf<PlayerCue?>(null)

    /** Where the remote's focus goes; see [PlayerFocus]. */
    val focus = PlayerFocus()

    /** What takes the remote's focus once the controls show. */
    var focusNext by mutableStateOf<FocusRequester?>(null)

    /** The top-bar button that opened the panel, which takes focus back when it closes. */
    private var opener: FocusRequester? = null

    /** The remote's seeking on the seek bar: the video follows once the remote rests on it. */
    val remoteSeek = TvSeek({ player.currentPosition }, { player.duration }, { player.seekTo(it) })

    fun reveal() {
        startedWithTitleOnly = false
        controls = true
        touch++
    }

    fun toggle() {
        if (controls && !startedWithTitleOnly) controls = false else reveal()
    }

    fun openPanel(next: PlayerPanel, from: FocusRequester?) {
        opener = from
        panel = next
    }

    fun closeSettings() {
        panel = null
        reveal()
        if (tv) focusNext = opener
    }

    /** Shows the controls with the remote's focus on [target]. */
    fun showControls(target: FocusRequester) {
        reveal()
        focusNext = target
    }

    /**
     * Keys the activity hands over. On a phone's keyboard, OK toggles playback and left/right seek; on a TV, rewind
     * and fast-forward move the seeker as its left and right do. Every key shows the controls.
     */
    fun onKey(key: PlayerKey) {
        when (key) {
            PlayerKey.TOGGLE -> playback.togglePlay()
            PlayerKey.PLAY -> playback.play()
            PlayerKey.PAUSE -> playback.pause()
            PlayerKey.SEEK_BACK -> if (tv) remoteStep(forward = false) else seek(-PLAYER_KEY_SEEK_MS)
            PlayerKey.SEEK_FORWARD -> if (tv) remoteStep(forward = true) else seek(PLAYER_KEY_SEEK_MS)
            PlayerKey.REVEAL -> Unit
        }
        reveal()
    }

    private fun remoteStep(forward: Boolean) {
        remoteSeek.step(forward, SystemClock.uptimeMillis())
        focusNext = focus.seeker
    }

    fun setLevel(feedback: LevelFeedback?) {
        if (feedback != null) {
            cue = PlayerCue.Level(feedback)
        } else if (cue is PlayerCue.Level) {
            cue = null
        }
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
        if (controls) touch++
    }
}

@Composable
private fun PlayerOverlayEffects(overlay: PlayerOverlay, playing: Boolean, pip: Boolean) {
    val seeking = overlay.remoteSeek.pendingMs
    val seekPresses = overlay.remoteSeek.presses
    LaunchedEffect(overlay.touch, playing, overlay.settings, pip, overlay.scrubbing, seeking) {
        val canAutoHide = !overlay.settings && !pip && !overlay.scrubbing && seeking == null
        if (playing && canAutoHide) {
            delay(3_200)
            overlay.controls = false
        } else {
            overlay.controls = true
        }
    }
    LaunchedEffect(overlay.cue) {
        val cue = overlay.cue
        if (cue != null && cue !is PlayerCue.Level) {
            delay(960)
            overlay.cue = null
        }
    }
    LaunchedEffect(pip) {
        if (pip) {
            overlay.panel = null
            overlay.cue = null
        }
    }
    // The video follows the remote's seeking once it rests.
    LaunchedEffect(seeking, seekPresses) {
        if (seeking == null) return@LaunchedEffect
        delay(TV_SEEK_SETTLE_MS)
        overlay.remoteSeek.commit()
    }
}

/**
 * On a TV, keeps the remote's focus where it can act: on the control asked for once the controls show, and back on
 * the video once they hide.
 */
@Composable
private fun PlayerRemoteEffects(overlay: PlayerOverlay, playWanted: Boolean, pip: Boolean) {
    // While it plays, or buffers to, Back first hides the controls, then closes the player. Paused, the controls stay,
    // so it closes.
    BackHandler(overlay.fullControls && playWanted) { overlay.controls = false }
    val next = overlay.focusNext
    val controls = overlay.fullControls
    LaunchedEffect(next, controls) {
        if (next == null || !controls) return@LaunchedEffect
        focusAfterLayout(next, overlay.focus.seeker)
        overlay.focusNext = null
    }
    LaunchedEffect(controls, overlay.settings, pip) {
        if (controls || overlay.settings || pip) return@LaunchedEffect
        withFrameNanos {}
        overlay.focus.video.requestFocus()
    }
}

/** Under a remote, moving through the controls keeps them up. */
private fun Modifier.remoteKeepsControlsUp(overlay: PlayerOverlay): Modifier = if (overlay.tv) {
    onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown) overlay.touch++
        false
    }
} else {
    this
}

/** The playback's shared status and the video's size, sampled for the screen. */
private data class PlayerClock(
    val status: PlaybackStatus = PlaybackStatus(),
    val videoSize: VideoSize = VideoSize.UNKNOWN,
) {
    val position: Long get() = status.positionMs
    val duration: Long get() = status.durationMs

    /** Frames advance; a stall for media is not playing. */
    val playing: Boolean get() = status.playing
}

@Composable
private fun rememberPlayerClock(playback: PhonePlayback): PlayerClock {
    var clock by remember(playback) { mutableStateOf(PlayerClock()) }
    LaunchedEffect(playback) {
        while (isActive) {
            clock = PlayerClock(playback.status, playback.player.videoSize)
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
    scale: Float,
    translationX: Float,
    onVideoView: (View?) -> Unit,
    ambientGlowEnabled: Boolean,
    controlsVisible: Boolean,
    onViewportSize: (IntSize) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safe = symmetricPlayerInsets()
    val density = LocalDensity.current
    var glow by remember { mutableStateOf<PhoneVideoGlow?>(null) }
    val pausedPosition = if (clock.playing) null else clock.position
    LaunchedEffect(glow, ambientGlowEnabled, clock.playing, pausedPosition, clock.videoSize) {
        glow?.sampleWhilePlaying(ambientGlowEnabled, clock.playing)
    }
    Box(modifier) {
        glow?.let { backdrop ->
            AndroidView(factory = { backdrop }, modifier = Modifier.matchParentSize())
        }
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
                    glow = createPhoneVideoGlow()
                    onVideoView(videoSurfaceView)
                }
            },
            modifier = Modifier.fillMaxSize().onSizeChanged(onViewportSize),
            update = {
                // The next episode's session brings a player of its own.
                it.player = player
                // Kept on while play is wanted, through stalls for media too.
                it.keepScreenOn = clock.status.showsPause
                it.videoSurfaceView?.apply {
                    if (scaleX != scale || this.translationX != translationX) {
                        scaleX = scale
                        scaleY = scale
                        this.translationX = translationX
                        glow?.invalidate()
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
                glow = null
                onVideoView(null)
                it.player = null
            },
        )
    }
}

@Composable
private fun SkipIntro(
    visible: Boolean,
    focus: PlayerFocus?,
    interval: IntroInterval?,
    skip: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.fastSpatialSpec()) { it / 3 },
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        FilledTonalButton(
            onClick = { interval?.let { skip(it.endMs) } },
            modifier = Modifier.playerBackdrop(CircleShape, playerShade).then(
                // Under a remote: Left goes to play/pause and Down to the seeker.
                focus?.let {
                    Modifier.focusRequester(it.skip).focusProperties {
                        left = it.play
                        down = it.seeker
                    }
                } ?: Modifier,
            ),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = if (focused) playerInk else Color.Transparent,
                contentColor = if (focused) Color.Black else playerInk,
            ),
            interactionSource = interaction,
        ) { Text("Skip intro") }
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
    skipShown: Boolean,
    modifier: Modifier = Modifier,
) {
    val safe = symmetricPlayerInsets()
    val tv = LocalPlayerRemote.current
    val focus = overlay.focus
    val playShown = playback.error == null && !playback.loading
    val visible = overlay.controls && !overlay.settings
    val fullControls = overlay.fullControls
    val motion = MaterialTheme.motionScheme
    val effects = motion.fastEffectsSpec<Float>()
    val slide = motion.fastSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val scale = motion.fastSpatialSpec<Float>()
    val remoteFocus = focus.takeIf { tv }
    Box(modifier) {
        PlayerShades(visible, fullControls, Modifier.matchParentSize())
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(effects) + slideInVertically(slide) { -it / 6 },
            exit = fadeOut(effects) + slideOutVertically(slide) { -it / 6 },
        ) {
            PlayerTopBar(
                playback,
                fullControls,
                canUsePip,
                close,
                enterPip,
                openPanel = overlay::openPanel,
                below = if (playShown) focus.play else FocusRequester.Default,
                focus = focus,
            )
        }
        if (playShown) {
            AnimatedVisibility(
                fullControls,
                modifier = Modifier.align(Alignment.Center),
                enter = fadeIn(effects) + scaleIn(scale, initialScale = .87f),
                exit = fadeOut(effects) + scaleOut(scale, targetScale = .94f),
            ) {
                PlayPauseButton(
                    clock.status.showsPause,
                    onToggle = {
                        playback.togglePlay()
                        overlay.reveal()
                    },
                    modifier = Modifier.remotePlayPaths(remoteFocus, skipShown),
                )
            }
        }
        AnimatedVisibility(
            fullControls,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(effects) + slideInVertically(slide) { it / 6 },
            exit = fadeOut(effects) + slideOutVertically(slide) { it / 6 },
        ) {
            Timeline(
                playback,
                clock,
                showRemaining = showRemaining,
                toggleTime = {
                    toggleTime()
                    overlay.reveal()
                },
                onScrub = { active ->
                    overlay.scrubbing = active
                    if (!active) overlay.reveal()
                },
                remote = if (tv) overlay.remoteSeek else null,
                onPress = {
                    playback.togglePlay()
                    overlay.reveal()
                },
                seekerPaths = { remoteSeekerPaths(remoteFocus, playShown) },
                modifier = Modifier.fillMaxWidth()
                    .padding(
                        start = safe.side + 20.dp,
                        end = safe.side + 20.dp,
                        top = 10.dp,
                        bottom = safe.bottom + 24.dp,
                    ),
            )
        }
    }
}

/** The shades behind the controls: the title's corner, the top and the bottom. */
@Composable
private fun PlayerShades(visible: Boolean, fullControls: Boolean, modifier: Modifier = Modifier) {
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    Box(modifier) {
        AnimatedVisibility(visible, Modifier.matchParentSize(), enter = fadeIn(effects), exit = fadeOut(effects)) {
            Box(Modifier.fillMaxSize()) {
                val edge = Color.Black.copy(alpha = if (fullControls) .74f else .62f)
                val middle = Color.Black.copy(alpha = if (fullControls) .28f else .22f)
                Box(
                    Modifier.align(Alignment.TopStart)
                        .fillMaxWidth(if (fullControls) 1f else .65f)
                        .fillMaxHeight(if (fullControls) .40f else .30f)
                        .background(
                            if (fullControls) {
                                Brush.verticalGradient(0f to edge, .49f to middle, 1f to Color.Transparent)
                            } else {
                                Brush.radialGradient(
                                    0f to edge,
                                    .55f to middle,
                                    1f to Color.Transparent,
                                    center = androidx.compose.ui.geometry.Offset.Zero,
                                )
                            },
                        ),
                )
            }
        }
        AnimatedVisibility(fullControls, Modifier.matchParentSize(), enter = fadeIn(effects), exit = fadeOut(effects)) {
            Box(Modifier.fillMaxSize()) {
                val edge = Color.Black.copy(alpha = .74f)
                val middle = Color.Black.copy(alpha = .28f)
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(.46f)
                        .background(Brush.verticalGradient(0f to Color.Transparent, .51f to middle, 1f to edge)),
                )
            }
        }
    }
}

@Composable
private fun PlayerTopBar(
    playback: PhonePlayback,
    fullControls: Boolean,
    canUsePip: Boolean,
    close: () -> Unit,
    enterPip: () -> Unit,
    openPanel: (PlayerPanel, FocusRequester?) -> Unit,
    below: FocusRequester,
    focus: PlayerFocus,
    modifier: Modifier = Modifier,
) {
    val safe = symmetricPlayerInsets()
    val cast = rememberCastAvailability()
    val tv = LocalPlayerRemote.current
    // On a TV, down from the top bar goes to play/pause. While only the title shows, as playback starts, the remote
    // can't land on Back: the window's first focus would go to it and show there before the remote is touched. The
    // video holds focus instead, so the remote's first press brings up the controls.
    val remotePaths = if (tv) {
        Modifier.focusProperties {
            down = below
            canFocus = fullControls
        }
    } else {
        Modifier
    }
    Row(
        modifier = modifier.fillMaxWidth()
            .padding(start = safe.side + 16.dp, end = safe.side + 16.dp, top = safe.top + 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlayerIcon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", close, remotePaths)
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
        if (fullControls) {
            // One button for every other screen: Quay's own devices and Cast. A TV plays what it is asked to itself.
            if (!tv) {
                PlayerIcon(
                    if (cast.connected) Icons.Rounded.CastConnected else Icons.Rounded.Devices,
                    "Play on",
                    { openPanel(PlayerPanel.CONNECT, null) },
                )
            }
            if (canUsePip && !cast.connected) {
                PlayerIcon(
                    Icons.Rounded.PictureInPictureAlt,
                    "Picture in picture",
                    enterPip,
                    remotePaths,
                )
            }
            PlayerIcon(
                Icons.Rounded.ClosedCaption,
                "Audio and subtitles",
                { openPanel(PlayerPanel.TRACKS, focus.tracks) },
                Modifier.focusRequester(focus.tracks).then(remotePaths),
            )
            PlayerIcon(
                Icons.Rounded.Settings,
                "Playback settings",
                { openPanel(PlayerPanel.SETTINGS, focus.settings) },
                Modifier.focusRequester(focus.settings).then(remotePaths),
            )
        }
    }
}

@Composable
private fun Timeline(
    playback: PhonePlayback,
    clock: PlayerClock,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    onScrub: (Boolean) -> Unit,
    remote: TvSeek?,
    onPress: () -> Unit,
    seekerPaths: Modifier.() -> Modifier,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        PlayerSeeker(
            playback = playback,
            onScrub = onScrub,
            remote = remote,
            onPress = onPress,
            modifier = Modifier.seekerPaths(),
        ) { fraction ->
            val duration = clock.duration
            TimePill((duration * fraction.toDouble()).roundToLong(), duration, showRemaining, toggleTime)
        }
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
    // The remote passes over it: elapsed or remaining time is a choice for touch.
    val remote = LocalPlayerRemote.current
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .playerBackdrop(CircleShape)
            .focusProperties { canFocus = !remote }
            .clickable(onClick = onToggle)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        val seconds = if (remaining) "−" + timestamp(duration - position + 999) else timestamp(position)
        Text(
            text = seconds + " / " + timestamp(duration),
            color = playerInk,
            style = MaterialTheme.typography.labelMedium,
        )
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
    val interaction = remember { MutableInteractionSource() }
    // Under a remote, the focused button turns light, to be seen from the couch.
    val focused = LocalPlayerRemote.current && interaction.collectIsFocusedAsState().value
    IconButton(
        onClick = click,
        modifier = modifier.then(if (focused) Modifier.background(playerInk, CircleShape) else Modifier),
        enabled = enabled,
        interactionSource = interaction,
    ) {
        val ink = if (focused) Color.Black else playerInk
        Icon(icon, contentDescription = label, tint = ink.copy(alpha = if (enabled) 1f else 0.45f))
    }
}

@Composable
private fun PlayerStatus(playback: PhonePlayback, modifier: Modifier = Modifier) {
    val error = playback.error
    when {
        error != null -> PlayerRetry(error, playback::load, modifier)
        playback.loading -> CircularProgressIndicator(modifier = modifier, color = playerInk)
    }
}

@Composable
private fun PlayerRetry(message: String, retry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.playerBackdrop(MaterialTheme.shapes.large, playerShade).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, color = playerInk)
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(
            onClick = retry,
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = playerInk, contentColor = Color.Black),
        ) { Text("Retry") }
    }
}

/** Where the video plays while it is on a Cast device, in place of the picture. */
@Composable
private fun CastingLabel(playback: PhonePlayback, modifier: Modifier = Modifier) {
    val cast = rememberCastAvailability()
    if (!cast.connected || !playback.castable) return
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Rounded.CastConnected, contentDescription = null, tint = playerInk, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(12.dp))
        Text(
            cast.deviceName?.let { "Playing on $it" } ?: "Playing on a Cast device",
            color = playerInk,
            style = MaterialTheme.typography.titleMedium,
        )
    }
}
