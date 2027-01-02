package io.github.bierdav.quay

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.LocalActivity
import androidx.annotation.LayoutRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import io.github.bierdav.quay.shared.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import quay.player.PlaybackPhase
import quay.ui.i18n.quayString
import quay.ui.player.FullscreenTransition
import quay.ui.player.PlayerElsewhere
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerIconButton
import quay.ui.player.PlayerProcessingStatus
import quay.ui.player.PlayerScaffold
import quay.ui.player.PlayerVideoFrame
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.player.VideoZoom
import quay.ui.player.playerInsets
import quay.ui.player.rememberPlayerHud
import quay.ui.player.rememberPlayerSkips
import quay.ui.resources.Res
import quay.ui.resources.player_pip
import quay.ui.resources.player_playing_cast
import quay.ui.resources.player_playing_on
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.ProvideArtwork
import quay.ui.shared.rememberNextEpisode
import quay.ui.shared.tv.LocalTvRemote
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope

/**
 * The player on Android phones and TVs: the screen every platform shares ([PlayerScaffold]) over Media3's video, with
 * what only Android has on top. The video scales itself for the HUD's video sizes, so picture in picture and the
 * ambient glow behind it follow; a pinch picks the size, and swipes along the edges set the brightness and volume. In
 * picture in picture only the video shows. On a TV the remote moves through the HUD as on every TV ([TvRemoteScope]);
 * the activity's media keys ([keys]) reach the player either way.
 */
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
    playNext: ((PlaybackRequest) -> Boolean)? = null,
    onBack: () -> Unit = close,
) {
    val remote = remember { TvRemote() }
    // A docked TV player cannot offer the credits controls. Advancing there would reopen it full screen.
    val skips = rememberPlayerSkips(playback.store, playback.slot.videoId, playback)
    // Setting a skip at the end of an episode is no time to leave it.
    val offersNext = playNext != null && !(tv && pip) && !skips.editing
    val next = rememberPhoneNextEpisode(playback, skips.outroStartMs, enabled = offersNext) { following ->
        playNext?.invoke(following) == true
    }
    val activity = LocalActivity.current as Activity
    val levels = remember(activity) { PlayerLevels(activity) }
    LaunchedEffect(levels) { levels.applyVolumeChanges() }
    var level by remember { mutableStateOf<LevelFeedback?>(null) }
    val hud = rememberPlayerHud(playback)
    LaunchedEffect(remote, hud, keys) { keys.collect { key -> key.media?.let(remote::press) ?: hud.reveal() } }
    val extras = rememberPhonePlayerExtras(playback, pip, canUsePip && !tv, enterPip)
    val video = remember { PhoneVideoState() }
    val displayInsets = if (pip) VideoDisplayInsets.Zero else videoDisplayInsetsPx()
    val modeScales = remember(video.viewport, playback.videoSize, displayInsets) {
        VideoZoom.entries.map { it to it.scale(video.viewport, playback.videoSize, displayInsets) }
    }
    // Edge swipes start no brightness or volume change where the system takes them, nor under a cutout.
    val gestureInsets = WindowInsets.safeDrawing.union(WindowInsets.mandatorySystemGestures).asPaddingValues()
    val screen = @Composable {
        ProvideArtwork(playback.store) {
            PlayerScaffold(
                playback = playback,
                hud = hud,
                window = PhonePlayerWindow,
                close = close,
                onBack = onBack,
                modifier = modifier.playerPinch(
                    enabled = !pip && !tv && !hud.panelOpen,
                    selectedZoom = hud.zoom,
                    modeScales = modeScales,
                    onPreview = video.zoom::preview,
                    onRelease = { mode ->
                        video.zoom.release()
                        mode?.let(hud::zoomTo)
                    },
                ),
                next = next,
                skips = skips.takeUnless { playback.trailer },
                extras = extras,
                processingStatus = {
                    val app = activity.application as QuayApplication
                    val host by app.connect.host.collectAsStateWithLifecycle()
                    val slot = playback.slot
                    if (!slot.trailer) PlayerProcessingStatus(slot.videoId, host?.connect?.processing)
                },
                // Even with the phone's bars hidden, the system takes a swipe up from the bottom edge.
                insets = if (tv) {
                    WindowInsets.safeDrawing
                } else {
                    playerInsets(WindowInsets.safeDrawing, WindowInsets.mandatorySystemGestures)
                },
                gestureModifier = if (tv) {
                    Modifier
                } else {
                    Modifier.padding(gestureInsets).levelGestures(levels) {
                        level = it
                    }
                },
                videoActions = if (tv) emptyList() else levelActions(levels),
                overlay = {
                    PlayerLevelHud(
                        level,
                        onChange = { target, value -> level = levels.set(target, value) },
                        onRelease = { level = null },
                        modifier = Modifier.padding(WindowInsets.safeDrawing.asPaddingValues()),
                    )
                },
            ) { frame, videoModifier ->
                PhoneVideo(playback, frame, video, pip, displayInsets, onVideoView, videoModifier, tv)
            }
        }
    }
    if (tv) {
        // The remote's Back goes to the player as on every TV, through the remote: left to Compose, it would only move
        // focus out of the focused control, and the TV's focus would hand it straight back. Showing only the video
        // (docked in a corner of the TV's pages, say), it leaves the remote's focus and Back to the screens around it.
        TvRemoteScope(
            remote,
            onExit = onBack,
            modifier = Modifier.onPreviewKeyEvent { it.backTo(remote) },
            active = !pip,
        ) { screen() }
    } else {
        CompositionLocalProvider(LocalTvRemote provides remote) { screen() }
    }
}

/** Takes the Back key for [remote], which goes back once it is let go. */
private fun KeyEvent.backTo(remote: TvRemote): Boolean {
    if (key != Key.Back) return false
    if (type == KeyEventType.KeyUp) remote.back()
    return true
}

/** What the phone adds to the shared player: picture in picture, Cast in the Connect card, and where it casts to. */
@Composable
private fun rememberPhonePlayerExtras(
    playback: PhonePlayback,
    pip: Boolean,
    canUsePip: Boolean,
    enterPip: () -> Unit,
): PlayerExtras {
    val cast = rememberCastAvailability()
    val enter by rememberUpdatedState(enterPip)
    return remember(playback, cast, pip, canUsePip) { PhonePlayerExtras(playback, cast, pip, canUsePip) { enter() } }
}

private class PhonePlayerExtras(
    private val playback: PhonePlayback,
    private val cast: CastAvailability,
    pip: Boolean,
    private val canUsePip: Boolean,
    private val enterPip: () -> Unit,
) : PlayerExtras {
    override val videoOnly = pip

    // One button for every other screen: Quay's own devices and Cast.
    override val hasConnect: Boolean get() = true

    override val connectIcon: ImageVector
        get() = if (cast.connected) Icons.Rounded.CastConnected else Icons.Rounded.Devices

    /** While a Cast device plays the stream, the player shows where, over the dimmed cover. */
    override val elsewhere: PlayerElsewhere?
        get() = if (cast.connected && playback.castable) {
            PlayerElsewhere(
                {
                    cast.deviceName?.let { quayString(Res.string.player_playing_on, it) }
                        ?: quayString(Res.string.player_playing_cast)
                },
                Icons.Rounded.CastConnected,
            )
        } else {
            null
        }

    @Composable
    override fun RowScope.Actions() {
        // While casting there is no video on the phone to keep watching in a window.
        if (canUsePip && !cast.connected) {
            PlayerIconButton(Icons.Rounded.PictureInPictureAlt, quayString(Res.string.player_pip), enterPip)
        }
    }

    @Composable
    override fun ColumnScope.ConnectPanel(close: () -> Unit) {
        PhoneConnectPanel(close)
    }
}

/** The phone's window: the whole screen, always, with no pointer to follow or full screen to go to. */
private object PhonePlayerWindow : PlayerWindow {
    override val isFullscreen = true
    override val canFullscreen = false
    override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
    override val pointer: Flow<PointerActivity> = emptyFlow()

    override fun setFullscreen(fullscreen: Boolean) = Unit

    override fun hideCursorUntilMouseMoves() = Unit
}

/**
 * The next episode in [playback]'s credits, which start at [outroStartMs] ([rememberNextEpisode]), counting down while
 * it plays (in picture in picture too); its player starts loading ahead of the credits ([PhonePlayback.preload]). None
 * while it casts: the Cast device has the remote's controls, and the next episode is started from them.
 */
@Composable
private fun rememberPhoneNextEpisode(
    playback: PhonePlayback,
    outroStartMs: Long?,
    enabled: Boolean,
    advance: (PlaybackRequest) -> Boolean,
): NextEpisodeState {
    val store = playback.store
    val slot = playback.slot
    val request = remember(playback) {
        PlaybackRequest(slot.titleId, slot.episodeId, slot.videoId, playback.title, playback.episode, slot.trailer)
    }
    val status = playback.status
    val next = rememberNextEpisode(
        store = store,
        request = request,
        outroStartMs = outroStartMs,
        positionMs = { playback.positionMs },
        durationMs = { playback.durationMs },
        counting = status.playing || status.phase == PlaybackPhase.ENDED,
        enabled = enabled && !playback.isCasting,
        advance = advance,
    )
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

/** The video's box, which the pinch's zoom levels are worked out from, and the pinch as it goes. */
private class PhoneVideoState {
    var viewport by mutableStateOf(IntSize.Zero)
    val zoom = ZoomMotion()
}

/**
 * Media3's video, scaled for the HUD's video size ([PlayerVideoFrame.zoom]) or as the pinch goes, with the ambient
 * glow behind it and its subtitles above the timeline; it keeps the screen on while play is wanted.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Suppress("LongParameterList") // The video, how it is scaled, and the window it may leave for picture in picture.
@Composable
private fun PhoneVideo(
    playback: PhonePlayback,
    frame: PlayerVideoFrame,
    state: PhoneVideoState,
    pip: Boolean,
    displayInsets: VideoDisplayInsets,
    onVideoView: (View?) -> Unit,
    modifier: Modifier = Modifier,
    tv: Boolean = false,
) {
    val player = playback.player
    val zoom = frame.zoom
    val settled = zoom.scale(state.viewport, playback.videoSize, displayInsets)
    val motion = state.zoom
    SettleZoom(motion, settled, pip)
    val scale = if (pip) 1f else motion.scale
    val translationX by animateFloatAsState(
        targetValue = if (pip || motion.pinching) 0f else zoom.translationX(displayInsets),
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "video-translation-x",
    )
    val subtitles = subtitlePadding(frame)
    val status = playback.status
    val layout = playerSurfaceLayout(tv, playback.hdr)
    var glow by remember(layout) { mutableStateOf<PhoneVideoGlow?>(null) }
    GlowSampling(glow, playback, on = !pip && zoom != VideoZoom.SCREEN)
    Box(modifier) {
        glow?.let { backdrop -> AndroidView(factory = { backdrop }, modifier = Modifier.matchParentSize()) }
        // A surface type is fixed once inflated, so a video that turns out to be HDR gets a view of its own.
        key(layout) {
            AndroidView(
                factory = { context ->
                    (LayoutInflater.from(context).inflate(layout, null) as PlayerView).apply {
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
                modifier = Modifier.fillMaxSize().onSizeChanged { state.viewport = it },
                update = {
                    // The next episode's session brings a player of its own.
                    it.player = player
                    // Kept on while play is wanted, through stalls for media too.
                    it.keepScreenOn = status.showsPause
                    it.videoSurfaceView?.place(scale, translationX) {
                        glow?.invalidate()
                        onVideoView(this)
                    }
                    it.subtitleView?.setPadding(subtitles[0], subtitles[1], subtitles[2], subtitles[3])
                },
                onRelease = {
                    glow = null
                    onVideoView(null)
                    it.player = null
                },
            )
        }
    }
}

/**
 * The video's view. A TextureView draws into the app's SDR window: a TV never switches to HDR for it, and an HDR
 * picture looks far too dark. A TV's HDR videos get a SurfaceView, which hands them to the panel as they are.
 */
@LayoutRes
internal fun playerSurfaceLayout(tv: Boolean, hdr: Boolean): Int =
    if (tv && hdr) R.layout.tv_hdr_player_surface else R.layout.phone_player_surface

/** Scales and moves the video's view; [moved] runs when that changed anything. */
private fun View.place(scale: Float, translationX: Float, moved: View.() -> Unit) {
    if (scaleX == scale && this.translationX == translationX) return
    scaleX = scale
    scaleY = scale
    this.translationX = translationX
    moved()
}

/** The ambient glow follows the video while it plays, and once more on each pause or seek; it is cleared when off. */
@Composable
private fun GlowSampling(glow: PhoneVideoGlow?, playback: PhonePlayback, on: Boolean) {
    val status = playback.status
    val enabled = on && !status.loading && playback.error == null
    val pausedPosition = if (status.playing) null else playback.positionMs
    LaunchedEffect(glow, enabled, status.playing, pausedPosition, playback.videoSize) {
        glow?.sampleWhilePlaying(enabled, status.playing)
    }
}

/**
 * Where the subtitles keep clear of, in pixels (left, top, right, bottom): the cutouts at the sides and top, and the
 * timeline below while the HUD shows.
 */
@Composable
private fun subtitlePadding(frame: PlayerVideoFrame): IntArray {
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    return with(LocalDensity.current) {
        val side = maxOf(safe.calculateLeftPadding(direction), safe.calculateRightPadding(direction)).roundToPx()
        intArrayOf(side, safe.calculateTopPadding().roundToPx(), side, frame.subtitleBottom.roundToPx())
    }
}

/** Eases the video to [target] once a pinch lets go or the size changes; picture in picture shows it unscaled. */
@Composable
private fun SettleZoom(motion: ZoomMotion, target: Float, pip: Boolean) {
    val settleSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    LaunchedEffect(target, motion.pinching, pip) {
        if (pip) {
            motion.reset()
        } else if (!motion.pinching) {
            motion.settle(target, settleSpec)
        }
    }
}

/** The video's scale: where a pinch has it ([preview]) while the fingers are down, then easing to the size picked. */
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
