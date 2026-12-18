package quay.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import coil3.compose.AsyncImage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import quay.data.sync.ProfileSyncStore
import quay.player.PlaybackPhase
import quay.ui.shared.NextEpisodeButtons
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.rememberNextEpisode
import quay.ui.shared.rememberOutroStartMs
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.LocalTvRemote
import quay.ui.shared.tv.RemoteMediaKey
import quay.ui.shared.tv.TV_SEEK_SETTLE_MS
import quay.ui.shared.tv.TvVerticalKeys
import kotlin.time.Clock

private const val SEEK_STEP_MS = 10_000L

private const val CONTROLS_TIMEOUT_MS = 3_000L

/**
 * The HUD's margin to the window's edges: half the phone player's while windowed, and three times that on
 * a whole desktop-sized screen in fullscreen (not on a phone's).
 */
private val HudMarginWindowed = 16.dp
private val HudMarginFullscreen = HudMarginWindowed * 3

/** An icon button draws its 40 dp circle (the hover glass) 4 dp inside its 48 dp touch target. */
private val IconButtonInset = 4.dp
private val TopRowHeight = 48.dp

/** Vertical center of the HUD's top row while windowed; the traffic lights line up with it. */
private val TopRowCenter = HudMarginWindowed - IconButtonInset + TopRowHeight / 2

private val TopBarBottom = 8.dp
private val TopBarHeight = TopRowCenter - TopRowHeight / 2 + TopRowHeight + TopBarBottom

/**
 * The back button is a pill as tall as an icon button's 40 dp circle, the arrow as far inside it as in
 * that circle, and the title after the arrow by the same gap the arrow keeps from the traffic lights.
 */
private val BackButtonHeight = 40.dp
private val IconButtonTarget = 48.dp
private val BackIconInset = 8.dp
private val BackTitleGap = 16.dp
private val BackButtonEnd = 16.dp

/** How far inside the HUD margin the seek line sits at its ends and below, so it reads as part of the HUD. */
private val SeekerInset = 8.dp

/**
 * Room under subtitles for the timeline while the HUD shows, besides the HUD's bottom margin: its 10 dp
 * top padding, the 40 dp time row, the fixed gap to the 4 dp seeker line and its inset below, and 16 dp
 * of air.
 */
private val SubtitleLift = 70.dp + HudMarginWindowed + SeekerInset

/** The smallest fullscreen that gets the wide margin: a desktop screen rather than a phone or tablet. */
private val LargeScreenWidth = 1000.dp
private val LargeScreenHeight = 600.dp

/** The HUD slides by a sixth of its height on the way in and out. */
private val TopBarSlide = TopBarHeight / 6

/**
 * Where the player puts the traffic lights, measured on the circles they draw rather than on their
 * frames: centered on the top row, as far from the left edge as from the top, and the back arrow after
 * the zoom circle by the gap it keeps from the title.
 */
private class TrafficLightLayout(metrics: TrafficLightMetrics) {
    private val margin = TopRowCenter - TrafficLightDiameter / 2
    private val zoomCircleEnd = margin + metrics.spacing * 2 + TrafficLightDiameter

    /** Distance from the window's left edge to the close button's center. */
    val firstCenter = margin + TrafficLightDiameter / 2
    val topBarStart = zoomCircleEnd + BackTitleGap - BackIconInset
}

/**
 * Full-window player modelled on the phone player, shared by the macOS app and the browser: the same
 * chrome, gradients, morphing play button, seeker and options drawer, plus pointer and keyboard input
 * (pointer reveal, click to pause, double-click and F for fullscreen, keyboard seeking and volume); a
 * tap reveals and hides the HUD on a touch screen. In a macOS window it shapes the window to the movie
 * and lets the traffic lights come and go with the HUD.
 *
 * [extras] runs alongside the session (to publish it to the system's Now Playing, say) and returns the
 * platform's [PlayerExtras]: its picture in picture, AirPlay and Cast buttons, and where the video plays
 * while it isn't here.
 *
 * In a show's credits it offers the next episode, counting down to it ([rememberNextEpisode]); [playNext] opens it,
 * on the player this session loaded for it ahead of the credits, so it starts at once. Without [playNext] the
 * player offers none.
 *
 * [newPlayer] makes the Nucleus player each session plays on; headless tests pass a fake one.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PlayerScreen(
    request: PlaybackRequest,
    store: ProfileSyncStore,
    backend: PlayerBackend,
    hostScope: CoroutineScope,
    window: PlayerWindow,
    close: () -> Unit,
    modifier: Modifier = Modifier,
    playNext: ((PlaybackRequest) -> Unit)? = null,
    newPlayer: () -> VideoPlayerState = { createVideoPlayerState() },
    extras: @Composable (PlayerSession) -> PlayerExtras = { PlayerExtras.None },
) {
    val scope = rememberCoroutineScope()
    val playback = remember(request) { PlayerSession(request, store, backend, hostScope, scope, newPlayer) }
    DisposableEffect(playback) {
        playback.load()
        onDispose { playback.close() }
    }
    val fullscreen = rememberFullscreen(window)
    val wideMargin = fullscreen.active && isLargeScreen()
    val hudMargin by animateDpAsState(
        if (wideMargin) HudMarginFullscreen else HudMarginWindowed,
        window.fullscreenMarginMotion(),
        label = "hud-margin",
    )
    val preview by produceState(PlayerPreview(), playback) { value = playback.preview() }
    val intro = playback.shownIntro(playback.intro.collectAsStateWithLifecycle(null).value)
    val overlay = remember(playback) { PlayerOverlay(playback) }
    var zoom by remember { mutableStateOf(VideoZoom.FIT) }
    var showRemaining by remember { mutableStateOf(false) }
    val haze = rememberHazeState()
    val focus = remember { FocusRequester() }
    val tv = LocalTvMode.current
    // On a TV, whether the remote has moved focus from the video onto one of the HUD's controls.
    var onControls by remember { mutableStateOf(false) }
    TvPanelFocus(overlay)
    val enterControls = rememberEnterControls(overlay)
    TvRemoteMediaKeys(overlay, enterControls, close)
    // Up and Down from the video go to the play button, whatever else the HUD shows; from a control they move focus.
    TvVerticalKeys { event -> !onControls && handleTvKey(event.key, overlay, onControls = false, enterControls) }
    PlayerOverlayEffects(overlay)
    val pointerInside = rememberPointerInside(overlay, window, fullscreen)
    // The HUD holds still through a fullscreen transition and catches up once it's over.
    val hostExtras = extras(playback)
    val next = rememberPlayerNextEpisode(playback, store, request, playNext, hostExtras)
    // Away, the session plays on with nothing of the player in the window: the app underneath has it, its back and its
    // keys, and the window its own shape again.
    if (hostExtras.away) return
    // Each time the player shows, so its keys work at once again after it was away.
    LaunchedEffect(Unit) { focus.requestFocus() }
    // Pinned while the video plays somewhere else (its play button and label are all there is to see) and
    // while the host asks, e.g. with its AirPlay menu open.
    val hudPinned = hostExtras.elsewhere != null || hostExtras.pinsControls || overlay.pinnedBy(onControls)
    val hudVisible = hudPinned || heldWhile(fullscreen.settling, overlay.controls && overlay.panel == null)
    val loading = rememberSteadyLoading(playback.loading)
    val back = playerBackHandler(overlay, { onControls }, { runCatching { focus.requestFocus() } }, close)
    val backProgress = (back.transitionState as? NavigationEventTransitionState.InProgress)?.latestEvent?.progress ?: 0f
    val lights = remember(window) {
        window.takeIf {
            it.hasTrafficLights
        }?.let { TrafficLightLayout(it.trafficLightMetrics() ?: TrafficLightMetrics.Default) }
    }
    PlayerWindowChrome(window, playback, preview.aspect, lights, fullscreen.active)
    PlayerCursor(window, hudVisible, pointerInside.value, fullscreen.settling)

    Box(
        modifier.fillMaxSize().clipToBounds().background(Color.Black)
            .onFocusChanged { onControls = tv && it.isOnChild() }
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                handlePlayerKey(event, tv, overlay, onControls, enterControls, fullscreen, close)
            }
            .pointerHoverIcon(PointerIcon.Default),
    ) {
        PlayerVideo(
            playback,
            zoom,
            preview.coverUrl,
            hostExtras.elsewhere != null,
            // A TV's web engine can't afford the HUD's live blur: its controls sit on their plain tint there.
            Modifier.fillMaxSize().hazeSourceUnless(tv, haze),
        )
        PlayerSubtitles(playback, hudVisible, hudMargin, Modifier.matchParentSize())
        PlayerTapLayer(playback, overlay, window, fullscreen, Modifier.matchParentSize())
        CompositionLocalProvider(LocalPlayerBackdrop provides haze.takeUnless { tv }) {
            PlayerChrome(
                playback = playback,
                overlay = overlay,
                window = window,
                lights = lights,
                fullscreen = fullscreen,
                close = close,
                showRemaining = showRemaining,
                toggleTime = { showRemaining = !showRemaining },
                intro = intro,
                margin = hudMargin,
                wideMargin = wideMargin,
                visible = hudVisible,
                loading = loading,
                extras = hostExtras,
                modifier = Modifier.matchParentSize(),
            )
            PlayerNextEpisode(next, hudVisible, hudMargin, Modifier.align(Alignment.BottomEnd))
            PlayerFeedback(overlay.cue)
            PlayerOptionsDrawer(
                panel = overlay.panel,
                playback = playback,
                intro = intro,
                zoom = zoom,
                onZoom = { zoom = it },
                onDismiss = overlay::closePanel,
                dismissProgress = backProgress,
                modifier = Modifier.matchParentSize(),
                extras = hostExtras,
                focus = overlay.panelFocus.takeIf { tv },
            )
            // Last, so neither the HUD's scrims nor a side card's scrim dim the spinner.
            PlayerStatus(playback, loading, Modifier.align(Alignment.Center))
        }
    }
}

/**
 * The episode after [request]'s, offered in its credits ([rememberNextEpisode]) while it plays here rather than
 * somewhere the host's [extras] took it; it starts loading ahead of them ([PlayerSession.preload]) and [playNext]
 * opens it on the player that loaded it.
 */
@Composable
private fun rememberPlayerNextEpisode(
    playback: PlayerSession,
    store: ProfileSyncStore,
    request: PlaybackRequest,
    playNext: ((PlaybackRequest) -> Unit)?,
    extras: PlayerExtras,
): NextEpisodeState {
    val here = !extras.away && extras.elsewhere == null
    val status = playback.status
    val next = rememberNextEpisode(
        store = store,
        request = request,
        outroStartMs = rememberOutroStartMs(store, request.videoId),
        positionMs = { playback.positionMs },
        durationMs = { playback.durationMs },
        counting = status.playing || status.phase == PlaybackPhase.ENDED,
        enabled = playNext != null && here,
    ) { following ->
        // Left from its credits, the episode counts as watched, however early they start.
        playback.finish()
        playback.handOver(following)
        playNext?.invoke(following)
    }
    LaunchedEffect(next) { snapshotFlow { next.preload }.collect { if (it) next.next?.let(playback::preload) } }
    return next
}

/**
 * The next episode's buttons at the bottom end, whether the HUD shows or not: above the timeline while it does, in
 * the HUD's margin while it doesn't.
 */
@Composable
private fun PlayerNextEpisode(next: NextEpisodeState, hudVisible: Boolean, margin: Dp, modifier: Modifier = Modifier) {
    val motion = MaterialTheme.motionScheme
    val bottom by animateDpAsState(
        if (hudVisible) SubtitleLift + margin else margin,
        motion.fastSpatialSpec(),
        label = "next-episode-lift",
    )
    AnimatedVisibility(
        visible = next.visible,
        modifier = modifier.padding(end = margin, bottom = bottom),
        enter = fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.fastSpatialSpec()) { it / 2 },
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        NextEpisodeButtons(
            next,
            container = Color.Transparent,
            fill = playerInk.copy(alpha = NEXT_FILL_ALPHA),
            ink = playerInk,
            // The play button's glass, as the timeline's chips wear it.
            glass = { playerBackdrop(CircleShape) },
        )
    }
}

private const val NEXT_FILL_ALPHA = 0.32f

/** The intro to skip: one set here, else the synced one, unless that is a manual one this session ignores. */
private fun PlayerSession.shownIntro(synced: IntroInterval?): IntroInterval? =
    introOverride ?: synced?.takeUnless { it.manual && ignoreSyncedManualIntro }

/** Whether the pointer is over the window; the HUD shows while it moves and hides once it leaves. */
@Composable
private fun rememberPointerInside(
    overlay: PlayerOverlay,
    window: PlayerWindow,
    fullscreen: FullscreenState,
): State<Boolean> {
    val inside = remember { mutableStateOf(true) }
    // Going in or out of fullscreen moves the window under a cursor that stays put, which reports as a
    // move. When the HUD was hidden as the transition began, the moves through it and the first one after
    // it don't bring the HUD back.
    val quiet = remember { booleanArrayOf(false) }
    LaunchedEffect(overlay, fullscreen) {
        snapshotFlow { fullscreen.settling }.collect { settling -> if (settling) quiet[0] = !overlay.controls }
    }
    LaunchedEffect(overlay, window) {
        // The window also reports a leave when something only briefly takes the pointer, with a move right
        // after, so a leave hides the HUD unless a move follows at once.
        window.pointer.collectLatest { activity ->
            if (activity == PointerActivity.MOVED) inside.value = true
            when {
                activity == PointerActivity.LEFT -> {
                    delay(LEAVE_GRACE_MS)
                    inside.value = false
                    overlay.hideNow()
                }

                quiet[0] && fullscreen.settling -> Unit

                quiet[0] -> {
                    quiet[0] = false
                    if (!overlay.controls) window.hideCursorUntilMouseMoves()
                }

                else -> overlay.reveal()
            }
        }
    }
    return inside
}

/**
 * Clicks on the video pause and double-clicks go fullscreen; a tap on a touch screen shows or hides the
 * HUD instead of pausing. Windowed on macOS, dragging the video moves the window.
 */
@Composable
private fun PlayerTapLayer(
    playback: PlayerSession,
    overlay: PlayerOverlay,
    window: PlayerWindow,
    fullscreen: FullscreenState,
    modifier: Modifier = Modifier,
) {
    var touched by remember { mutableStateOf(false) }
    Box(
        modifier.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press) {
                        touched = event.changes.first().type == PointerType.Touch
                    }
                }
            }
        }.pointerInput(overlay, window.canFullscreen) {
            detectTapGestures(
                onTap = {
                    when {
                        overlay.panel != null -> overlay.closePanel()
                        touched && overlay.controls -> overlay.hideNow()
                        touched -> overlay.reveal()
                        else -> playback.togglePlay()
                    }
                },
                onDoubleTap = if (window.canFullscreen) {
                    { fullscreen.toggle() }
                } else {
                    null
                },
            )
        }.dragsWindowAfterSlop(window, enabled = window.movable && !fullscreen.active),
    )
}

/**
 * Back (the swipe, the mouse's back button, the browser's Esc, a TV remote's Back) closes a side card, following the
 * swipe as it goes, then on a TV takes focus from the HUD's controls back to the video ([toVideo]), and otherwise
 * closes the player; never the screens underneath. [onControls] says whether a HUD control has a TV remote's focus.
 */
@Composable
private fun playerBackHandler(
    overlay: PlayerOverlay,
    onControls: () -> Boolean,
    toVideo: () -> Unit,
    close: () -> Unit,
) = rememberNavigationEventState(NavigationEventInfo.None).also { back ->
    NavigationBackHandler(
        back,
        isBackEnabled = true,
        onBackCompleted = {
            when {
                overlay.panel != null -> overlay.closePanel()

                onControls() -> {
                    toVideo()
                    overlay.hideNow()
                }

                else -> close()
            }
        },
    )
}

/** Whether focus is on something inside this node rather than on the node itself. */
private fun FocusState.isOnChild(): Boolean = hasFocus && !isFocused

private fun Modifier.hazeSourceUnless(off: Boolean, haze: HazeState): Modifier = if (off) this else hazeSource(haze)

@Suppress("LongParameterList") // Routes a key to the TV remote's handling or the keyboard's, each with its own needs.
private fun handlePlayerKey(
    event: KeyEvent,
    tv: Boolean,
    overlay: PlayerOverlay,
    onControls: Boolean,
    enterControls: (FocusRequester) -> Unit,
    fullscreen: FullscreenState,
    close: () -> Unit,
): Boolean = event.type == KeyEventType.KeyDown && if (tv) {
    handleTvKey(event.key, overlay, onControls, enterControls)
} else {
    handleKey(event.key, event.isMetaPressed, overlay, fullscreen, close)
}

/**
 * The remote on a TV, while the video has focus: OK plays and pauses, up or down bring the HUD up with focus on its
 * play button, from where the D-pad reaches every control, and left or right with focus on the seeker, which they
 * then move along the video. While a control has focus the keys are the control's and the D-pad's; Back returns to
 * the video.
 */
private fun handleTvKey(
    key: Key,
    overlay: PlayerOverlay,
    onControls: Boolean,
    enterControls: (FocusRequester) -> Unit,
): Boolean {
    if (onControls) {
        overlay.reveal()
        return false
    }
    when (key) {
        Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar -> {
            overlay.playback.togglePlay()
            overlay.reveal()
        }

        Key.DirectionLeft, Key.DirectionRight -> enterControls(overlay.seeker.focus)

        Key.DirectionUp, Key.DirectionDown -> enterControls(overlay.controlsFocus)

        else -> return false
    }
    return true
}

/**
 * Shows the HUD and, once it is laid out, moves focus onto one of its controls: the play button or the seeker (or its
 * first control without them, while the video loads).
 */
@Composable
private fun rememberEnterControls(overlay: PlayerOverlay): (FocusRequester) -> Unit {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    return remember(overlay, scope, focusManager) {
        { target ->
            overlay.reveal()
            scope.launch {
                // The HUD may be hidden and not composed yet: give it a frame to appear.
                withFrameNanos {}
                withFrameNanos {}
                if (runCatching { target.requestFocus() }.getOrDefault(false) != true) {
                    focusManager.moveFocus(FocusDirection.Enter)
                }
            }
        }
    }
}

/**
 * On a TV, an opened panel takes the remote's focus onto its first option, and keeps it there (see
 * [PlayerOptionsDrawer]); when the panel closes, focus goes back to the HUD button that opened it.
 */
@Composable
private fun TvPanelFocus(overlay: PlayerOverlay) {
    if (!LocalTvMode.current) return
    var opened by remember { mutableStateOf<PlayerPanel?>(null) }
    LaunchedEffect(overlay, overlay.panel) {
        val panel = overlay.panel
        val previous = opened
        opened = panel
        // The card, or the HUD around the opener, may only be composed in the next frames.
        withFrameNanos {}
        withFrameNanos {}
        if (panel != null) {
            runCatching { overlay.panelFocus.requestFocus(FocusDirection.Enter) }
        } else if (previous != null) {
            runCatching { overlay.panelOpeners.getValue(previous).requestFocus() }
        }
    }
}

/**
 * A TV remote's media keys play, pause and stop while the player shows; rewind and fast-forward move the seeker, as
 * the D-pad's left and right do on it, and put focus there.
 */
@Composable
private fun TvRemoteMediaKeys(overlay: PlayerOverlay, enterControls: (FocusRequester) -> Unit, close: () -> Unit) {
    val remote = LocalTvRemote.current ?: return
    val latestClose by rememberUpdatedState(close)
    val latestEnter by rememberUpdatedState(enterControls)
    LaunchedEffect(remote, overlay) {
        remote.mediaKeys.collect { key ->
            overlay.media(key, latestClose)
            if (key == RemoteMediaKey.REWIND || key == RemoteMediaKey.FAST_FORWARD) latestEnter(overlay.seeker.focus)
        }
    }
}

private fun handleKey(
    key: Key,
    meta: Boolean,
    overlay: PlayerOverlay,
    fullscreen: FullscreenState,
    close: () -> Unit,
): Boolean {
    if (meta) return false
    val playback = overlay.playback
    when (key) {
        Key.Spacebar, Key.K -> playback.togglePlay()
        Key.DirectionLeft, Key.J -> overlay.seek(-SEEK_STEP_MS)
        Key.DirectionRight, Key.L -> overlay.seek(SEEK_STEP_MS)
        Key.DirectionUp -> overlay.changeVolume(.1f)
        Key.DirectionDown -> overlay.changeVolume(-.1f)
        Key.M -> overlay.toggleMute()
        Key.F -> if (fullscreen.canToggle) fullscreen.toggle() else return false
        Key.Escape -> if (overlay.panel != null) overlay.closePanel() else close()
        else -> return false
    }
    return true
}

@Stable
private class PlayerOverlay(val playback: PlayerSession) {
    var controls by mutableStateOf(true)

    /** How many HUD parts (top bar, play button, timeline) the pointer is over. */
    var hoveredParts by mutableIntStateOf(0)
    var scrubbing by mutableStateOf(false)
    var panel by mutableStateOf<PlayerPanel?>(null)
    var touch by mutableLongStateOf(0)
    var cue by mutableStateOf<PlayerCue?>(null)
    private var mutedVolume = 1f

    fun reveal() {
        controls = true
        touch++
    }

    fun hideNow() {
        if (panel == null && !scrubbing) controls = false
    }

    /** On a TV, the HUD's buttons that open each panel, so focus goes back to the opener when the panel closes. */
    val panelOpeners = PlayerPanel.entries.associateWith { FocusRequester() }

    /** The open panel's card, which a TV remote's focus moves into while the panel shows. */
    val panelFocus = FocusRequester()

    /** Whether a TV remote's focus on the player's controls keeps the HUD up: not while it is in a panel. */
    fun pinnedBy(onControls: Boolean): Boolean = onControls && panel == null

    fun openPanel(next: PlayerPanel) {
        panel = next
        reveal()
    }

    fun closePanel() {
        panel = null
        reveal()
    }

    /** The play button, where a TV remote's focus lands when it moves from the video onto the HUD. */
    val controlsFocus = FocusRequester()

    /** The seeker as a TV remote drives it. */
    val seeker = TvSeeker(playback)

    fun media(key: RemoteMediaKey, close: () -> Unit) {
        val player = playback.player
        when (key) {
            RemoteMediaKey.PLAY_PAUSE -> playback.togglePlay()
            RemoteMediaKey.PLAY -> if (!player.isPlaying) playback.togglePlay()
            RemoteMediaKey.PAUSE -> if (player.isPlaying) playback.togglePlay()
            RemoteMediaKey.STOP -> close()
            RemoteMediaKey.REWIND -> seeker.step(forward = false, now = nowMillis())
            RemoteMediaKey.FAST_FORWARD -> seeker.step(forward = true, now = nowMillis())
        }
        reveal()
    }

    fun seek(by: Long) {
        if (playback.durationMs <= 0) return
        playback.seekBy(by)
        val now = nowMillis()
        val previous = cue as? PlayerCue.Seek
        val repeat = previous?.takeIf { now - it.at < 650 && (it.millis > 0) == (by > 0) }
        cue = PlayerCue.Seek((repeat?.millis ?: 0) + by, now)
        if (controls) touch++
    }

    fun changeVolume(by: Float) {
        val player = playback.player
        player.volume = (player.volume + by).coerceIn(0f, 1f)
        cue = PlayerCue.Volume(player.volume, nowMillis())
    }

    fun toggleMute() {
        val player = playback.player
        if (player.volume > 0f) {
            mutedVolume = player.volume
            player.volume = 0f
        } else {
            player.volume = mutedVolume.takeIf { it > 0f } ?: 1f
        }
        cue = PlayerCue.Volume(player.volume, nowMillis())
    }
}

@Composable
private fun PlayerOverlayEffects(overlay: PlayerOverlay) {
    // The HUD follows the pointer: it hides shortly after the pointer rests anywhere but on the HUD.
    val seeking = overlay.seeker.pendingMs
    LaunchedEffect(overlay.touch, overlay.panel, overlay.scrubbing, overlay.hoveredParts, seeking) {
        val canAutoHide = overlay.panel == null && !overlay.scrubbing && overlay.hoveredParts == 0 && seeking == null
        if (canAutoHide) {
            delay(CONTROLS_TIMEOUT_MS)
            overlay.controls = false
        } else {
            overlay.controls = true
        }
    }
    LaunchedEffect(overlay.cue) {
        if (overlay.cue != null) {
            delay(960)
            overlay.cue = null
        }
    }
    // A TV remote's run of presses on the seeker seeks once, as soon as the remote rests.
    LaunchedEffect(seeking, overlay.seeker.presses) {
        if (seeking != null) {
            delay(TV_SEEK_SETTLE_MS)
            overlay.seeker.commit()
        }
    }
}

/** Skips past the intro while the playhead is in it; a chip like the time, at the timeline row's end. */
@Composable
private fun SkipIntro(
    interval: IntroInterval?,
    playback: PlayerSession,
    skip: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val position = playback.positionMs
    AnimatedVisibility(
        visible = interval?.contains(position) == true && interval.endMs < playback.durationMs,
        modifier = modifier,
        enter = fadeIn(motion.fastEffectsSpec()),
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        GlassChip(onClick = { interval?.let { skip(it.endMs) } }) {
            Text("Skip intro", color = playerInk, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun PlayerChrome(
    playback: PlayerSession,
    overlay: PlayerOverlay,
    window: PlayerWindow,
    lights: TrafficLightLayout?,
    fullscreen: FullscreenState,
    close: () -> Unit,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    intro: IntroInterval?,
    margin: Dp,
    wideMargin: Boolean,
    visible: Boolean,
    loading: Boolean,
    extras: PlayerExtras,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val effects = motion.fastEffectsSpec<Float>()
    val slide = motion.fastSpatialSpec<IntOffset>()
    val scale = motion.fastSpatialSpec<Float>()
    Box(modifier) {
        AnimatedVisibility(visible, Modifier.matchParentSize(), enter = fadeIn(effects), exit = fadeOut(effects)) {
            Scrims()
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(effects) + slideInVertically(slide) { -it / 6 },
            exit = fadeOut(effects) + slideOutVertically(slide) { -it / 6 },
        ) {
            if (lights != null) TrafficLightsFollow(transition, window, lights)
            PlayerTopBar(playback, overlay, window, lights, fullscreen, margin, wideMargin, close, extras)
        }
        if (playback.error == null && !loading) {
            AnimatedVisibility(
                visible,
                modifier = Modifier.align(Alignment.Center),
                enter = fadeIn(effects) + scaleIn(scale, initialScale = .87f),
                exit = fadeOut(effects) + scaleOut(scale, targetScale = .94f),
            ) {
                val elsewhere = extras.elsewhere
                PlayPauseButton(
                    elsewhere?.playing ?: playback.status.showsPause,
                    onToggle = elsewhere?.togglePlay ?: playback::togglePlay,
                    modifier = Modifier.chromeHover(overlay).pointerHoverIcon(PointerIcon.Hand)
                        .focusRequester(overlay.controlsFocus),
                )
            }
            extras.elsewhere?.let { elsewhere ->
                ElsewhereBadge(elsewhere, Modifier.align(Alignment.Center).belowPlayButton())
            }
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(effects) + slideInVertically(slide) { it / 6 },
            exit = fadeOut(effects) + slideOutVertically(slide) { it / 6 },
        ) {
            Timeline(
                playback,
                overlay,
                showRemaining = showRemaining,
                toggleTime = {
                    toggleTime()
                    overlay.reveal()
                },
                intro = intro,
                skipIntro = {
                    playback.seekTo(it)
                    overlay.reveal()
                },
                modifier = Modifier.fillMaxWidth()
                    .dragsWindow(window, enabled = window.movable && !fullscreen.active)
                    .padding(start = margin, end = margin, top = 10.dp, bottom = margin),
            )
        }
    }
}

/** Windowed, a press here that no control inside claims moves the window right away. */
private fun Modifier.dragsWindow(window: PlayerWindow, enabled: Boolean): Modifier = if (!enabled) {
    this
} else {
    pointerInput(window) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = true)
            window.startDrag()
        }
    }
}

/**
 * Windowed, dragging the video moves the window. Waiting for the touch slop keeps clicks (pause) and
 * double-clicks (fullscreen) working; the drag consumes the pointer, which cancels the pending tap.
 */
private fun Modifier.dragsWindowAfterSlop(window: PlayerWindow, enabled: Boolean): Modifier = if (!enabled) {
    this
} else {
    pointerInput(window) {
        detectDragGestures(onDragStart = { window.startDrag() }) { change, _ -> change.consume() }
    }
}

@Composable
private fun BoxScope.Scrims() {
    val edge = Color.Black.copy(alpha = .74f)
    val middle = Color.Black.copy(alpha = .28f)
    Box(
        Modifier.align(Alignment.TopStart).fillMaxWidth().fillMaxHeight(.32f)
            .background(Brush.verticalGradient(0f to edge, .49f to middle, 1f to Color.Transparent)),
    )
    Box(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(.38f)
            .background(Brush.verticalGradient(0f to Color.Transparent, .51f to middle, 1f to edge)),
    )
}

@Composable
private fun Modifier.chromeHover(overlay: PlayerOverlay): Modifier {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    if (hovered) {
        DisposableEffect(overlay) {
            overlay.hoveredParts++
            onDispose { overlay.hoveredParts-- }
        }
    }
    return hoverable(source)
}

@Composable
private fun PlayerTopBar(
    playback: PlayerSession,
    overlay: PlayerOverlay,
    window: PlayerWindow,
    lights: TrafficLightLayout?,
    fullscreen: FullscreenState,
    margin: Dp,
    wideMargin: Boolean,
    close: () -> Unit,
    extras: PlayerExtras,
    modifier: Modifier = Modifier,
) {
    // Windowed, the traffic lights sit in the top-left corner and the back button keeps clear of them; in
    // fullscreen they live in the menu-bar strip macOS slides in, and the back pill keeps the HUD margin.
    // Without traffic lights (the browser) the back pill keeps the margin throughout.
    val start by animateDpAsState(
        when {
            lights == null || fullscreen.active -> if (wideMargin) HudMarginFullscreen else HudMarginWindowed
            else -> lights.topBarStart
        },
        window.fullscreenMarginMotion(),
        label = "top-bar-start",
    )
    Row(
        // The whole strip, padding included, moves the window; the buttons claim their own presses.
        modifier = modifier.fillMaxWidth().chromeHover(overlay)
            .dragsWindow(window, enabled = window.movable && !fullscreen.active)
            .padding(
                start = start,
                end = margin - IconButtonInset,
                top = margin - IconButtonInset,
                bottom = TopBarBottom,
            )
            .heightIn(min = TopRowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            PlayerBackButton(
                buildAnnotatedString {
                    append(playback.title)
                    playback.episode?.let { episode ->
                        withStyle(SpanStyle(color = playerInk.copy(alpha = 0.72f), fontWeight = FontWeight.Normal)) {
                            append(" · $episode")
                        }
                    }
                },
                close,
            )
        }
        PlayerTopBarButtons(overlay, window, fullscreen, extras)
    }
}

/** The top bar's buttons after the title: Connect and the host's (not on a TV), the panels, and full screen. */
@Composable
private fun RowScope.PlayerTopBarButtons(
    overlay: PlayerOverlay,
    window: PlayerWindow,
    fullscreen: FullscreenState,
    extras: PlayerExtras,
) {
    // A TV is where the video plays, already full screen: none of the ways to play it elsewhere or bigger.
    val tv = LocalTvMode.current
    if (extras.hasConnect && !tv) {
        PlayerIconButton(
            Icons.Rounded.Devices,
            "Play on",
            { overlay.openPanel(PlayerPanel.CONNECT) },
            Modifier.focusRequester(overlay.panelOpeners.getValue(PlayerPanel.CONNECT)),
        )
    }
    if (!tv) with(extras) { Actions() }
    PlayerIconButton(
        Icons.Rounded.ClosedCaption,
        "Audio and subtitles",
        { overlay.openPanel(PlayerPanel.TRACKS) },
        Modifier.focusRequester(overlay.panelOpeners.getValue(PlayerPanel.TRACKS)),
    )
    PlayerIconButton(
        Icons.Rounded.Settings,
        "Playback settings",
        { overlay.openPanel(PlayerPanel.SETTINGS) },
        Modifier.focusRequester(overlay.panelOpeners.getValue(PlayerPanel.SETTINGS)),
    )
    if (window.canFullscreen && !tv) {
        PlayerIconButton(
            if (fullscreen.active) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
            if (fullscreen.active) "Exit full screen" else "Full screen",
            fullscreen::toggle,
        )
    }
}

@Composable
private fun Timeline(
    playback: PlayerSession,
    overlay: PlayerOverlay,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    intro: IntroInterval?,
    skipIntro: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    // On a TV the time is where the remote has moved the seeker to, until the video gets there.
    val position = overlay.seeker.pendingMs ?: playback.positionMs
    val duration = playback.durationMs
    val tv = LocalTvMode.current
    Column(modifier.chromeHover(overlay)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TimePill(position, duration, showRemaining, toggleTime)
            Spacer(Modifier.weight(1f))
            SkipIntro(intro, playback, skipIntro)
        }
        // The same gap however wide the HUD's margins grow.
        Spacer(Modifier.height(HudMarginWindowed))
        PlayerSeeker(
            positionMs = playback.positionMs,
            durationMs = duration,
            onSeek = { playback.seekTo(it) },
            onScrub = { active ->
                overlay.scrubbing = active
                if (!active) overlay.reveal()
            },
            modifier = Modifier.padding(start = SeekerInset, end = SeekerInset, bottom = SeekerInset),
            tv = overlay.seeker.takeIf { tv },
            onPress = {
                playback.togglePlay()
                overlay.reveal()
            },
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
    GlassChip(onClick = onToggle, modifier = modifier.widthIn(min = 120.dp)) {
        val shown = if (remaining) "−" + timestamp(duration - position + 999) else timestamp(position)
        Text(
            text = shown + " / " + timestamp(duration),
            color = playerInk,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** A pill of the play button's glass, as tall as an icon button's circle, for the timeline's row. */
@Composable
private fun GlassChip(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier
            .defaultMinSize(minHeight = BackButtonHeight)
            .playerBackdrop(CircleShape)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** The back arrow and the title as one button, its glass pill showing on hover like the icon buttons'. */
@Composable
private fun PlayerBackButton(title: AnnotatedString, click: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier.height(BackButtonHeight)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(source, indication = null, role = Role.Button, onClickLabel = "Back", onClick = click),
        contentAlignment = Alignment.CenterStart,
    ) {
        HoverGlass(source, CircleShape, Modifier.matchParentSize())
        Row(
            Modifier.padding(start = BackIconInset, end = BackButtonEnd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = playerInk)
            Text(
                title,
                color = playerInk,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = BackTitleGap),
            )
        }
    }
}

/** An icon in a 48 dp target whose 40 dp glass circle shows on hover: the player's top-bar button. */
@Composable
fun PlayerIconButton(icon: ImageVector, label: String, click: () -> Unit, modifier: Modifier = Modifier) {
    PlayerIconButton(label, click, modifier) { Icon(icon, contentDescription = null, tint = playerInk) }
}

/** [PlayerIconButton] around an icon the host draws itself, in [PlayerIconInk]. */
@Composable
fun PlayerIconButton(label: String, click: () -> Unit, modifier: Modifier = Modifier, icon: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier.size(IconButtonTarget)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(source, indication = null, role = Role.Button, onClickLabel = label, onClick = click)
            .semantics(mergeDescendants = true) { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        HoverGlass(source, CircleShape, Modifier.size(BackButtonHeight))
        icon()
    }
}

/** The color of the player's icons and text. */
val PlayerIconInk: Color get() = playerInk

/** The play button's glass, faded in while the pointer is on the button [source] belongs to. */
@Composable
private fun HoverGlass(source: InteractionSource, shape: Shape, modifier: Modifier = Modifier) {
    val hovered by source.collectIsHoveredAsState()
    val opacity by animateFloatAsState(
        if (hovered) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "hover-glass",
    )
    if (opacity > 0f) Box(modifier.graphicsLayer { alpha = opacity }.playerBackdrop(shape))
}

@Composable
private fun PlayerStatus(playback: PlayerSession, loading: Boolean, modifier: Modifier = Modifier) {
    val error = playback.error
    when {
        error != null -> PlayerRetry(error, playback::load, modifier)
        loading -> CircularProgressIndicator(modifier = modifier, color = playerInk)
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

/** Movie-shaped window, title bar and traffic lights while the player is open windowed; undone on close. */
@Composable
private fun PlayerWindowChrome(
    window: PlayerWindow,
    playback: PlayerSession,
    knownAspect: Float?,
    lights: TrafficLightLayout?,
    fullscreen: Boolean,
) {
    val engine = playback.player.playback
    // The synced metadata knows the shape before the stream does, so the window takes it right away.
    val aspect = if (engine.videoWidth > 0 && engine.videoHeight > 0) {
        engine.videoWidth.toFloat() / engine.videoHeight
    } else {
        knownAspect
    }
    LaunchedEffect(aspect, fullscreen) {
        if (aspect != null && !fullscreen) window.enterMovieMode(aspect)
    }
    // Fullscreen keeps Quay's own title bar, which Nucleus shows in the menu-bar strip with the lights.
    LaunchedEffect(window, fullscreen) {
        if (lights != null) window.setTitleBar(if (fullscreen) null else DpSize(lights.topBarStart, TopRowCenter * 2))
    }
    // Closing the player takes Quay out of fullscreen only when it wasn't fullscreen before the player,
    // and never back into it.
    val fullscreenBefore = remember(window) { window.isFullscreen }
    DisposableEffect(window) {
        onDispose {
            window.releaseButtons()
            window.setTitleBar(null)
            if (!fullscreenBefore && window.isFullscreen) window.setFullscreen(false)
            window.exitMovieMode()
        }
    }
}

/** The cursor hides with the HUD while it rests over the player. */
@Composable
private fun PlayerCursor(window: PlayerWindow, hudVisible: Boolean, pointerInside: Boolean, settling: Boolean) {
    // When the HUD times out under a resting pointer, the cursor goes with it until the mouse moves.
    LaunchedEffect(hudVisible) {
        if (!hudVisible && pointerInside) window.hideCursorUntilMouseMoves()
    }
    // macOS shows the cursor through a fullscreen transition; with the HUD hidden, it stays hidden, and
    // after it until the mouse moves unless the HUD came back or the pointer left meanwhile.
    val holdCursor = settling && !hudVisible && pointerInside
    val keepHidden by rememberUpdatedState(!hudVisible && pointerInside)
    DisposableEffect(window, holdCursor) {
        if (holdCursor) window.holdCursorHidden(true)
        onDispose {
            if (holdCursor) {
                window.holdCursorHidden(false)
                if (keepHidden) window.hideCursorUntilMouseMoves()
            }
        }
    }
}

/**
 * Drives the traffic lights from the top bar's own enter/exit transition, so they fade and slide on the
 * same clock as the HUD rather than on a parallel animation that drifts a frame or two ahead.
 */
@Composable
private fun TrafficLightsFollow(
    transition: Transition<EnterExitState>,
    window: PlayerWindow,
    lights: TrafficLightLayout,
) {
    val motion = MaterialTheme.motionScheme
    val alpha by transition.animateFloat({ motion.fastEffectsSpec() }, label = "traffic-lights-fade") {
        if (it == EnterExitState.Visible) 1f else 0f
    }
    val offset by transition.animateDp({ motion.fastSpatialSpec() }, label = "traffic-lights-slide") {
        if (it == EnterExitState.Visible) 0.dp else -TopBarSlide
    }
    // Read here, during composition, so every animation frame recomposes and pushes the new spot; read
    // inside the side effect only, the values would never trigger it again.
    val center = TopRowCenter + offset
    val opacity = alpha
    SideEffect { window.placeButtons(lights.firstCenter, center, opacity) }
    // Once the exit finishes the top bar leaves composition; the lights stay hidden until it returns.
    DisposableEffect(window) { onDispose { window.placeButtons(lights.firstCenter, TopRowCenter - TopBarSlide, 0f) } }
}

@Composable
private fun PlayerVideo(
    playback: PlayerSession,
    zoom: VideoZoom,
    coverUrl: String?,
    elsewhere: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier.background(Color.Black)) {
        PlayerVideoSurface(playback.player, zoom.contentScale, Modifier.fillMaxSize())
        // The show's cover instead of black until the video has a frame of its own to show, and while it
        // plays somewhere else (picture in picture, AirPlay, Cast).
        AnimatedVisibility(
            elsewhere || (coverUrl != null && !playback.showsVideo),
            Modifier.matchParentSize(),
            enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.slowEffectsSpec()),
        ) {
            AsyncImage(
                coverUrl,
                contentDescription = null,
                Modifier.fillMaxSize().background(Color.Black),
                contentScale = ContentScale.Crop,
                alpha = if (elsewhere) ELSEWHERE_COVER_ALPHA else 1f,
            )
        }
    }
}

private const val ELSEWHERE_COVER_ALPHA = 0.35f

/** Says where the video plays (AirPlay, Cast, picture in picture), in a pill under the play button. */
@Composable
private fun ElsewhereBadge(elsewhere: PlayerElsewhere, modifier: Modifier = Modifier) {
    Row(
        modifier.playerBackdrop(
            CircleShape,
            playerShade,
        ).padding(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(elsewhere.icon, contentDescription = null, tint = playerInk, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(elsewhere.label, color = playerInk, style = MaterialTheme.typography.labelLarge)
    }
}

/** Centered in its parent, moves the element down to just under the centered play button. */
private fun Modifier.belowPlayButton(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) {
        placeable.place(0, (PlayPauseSize / 2 + BadgeGap).roundToPx() + placeable.height / 2)
    }
}

private val BadgeGap = 16.dp

@Composable
private fun PlayerSubtitles(playback: PlayerSession, hudVisible: Boolean, margin: Dp, modifier: Modifier = Modifier) {
    val player = playback.player
    val bottom by animateDpAsState(
        if (hudVisible) SubtitleLift + margin else 48.dp,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "subtitle-lift",
    )
    val cues = if (playerOwnsSubtitles) player.cues else emptyList()
    Box(modifier.padding(start = 48.dp, end = 48.dp, bottom = bottom), contentAlignment = Alignment.BottomCenter) {
        if (cues.isNotEmpty()) {
            Text(
                cues.joinToString("\n"),
                style = player.subtitleTextStyle.copy(textAlign = TextAlign.Center),
                modifier = Modifier.background(player.subtitleBackgroundColor, RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

/**
 * [loading], once a stall has lasted [LOADING_GRACE_MS]: resuming playback stalls for a frame, which would
 * otherwise swap the play button for the spinner and bring it back without its morph.
 */
@Composable
private fun rememberSteadyLoading(loading: Boolean): Boolean {
    var steady by remember { mutableStateOf(loading) }
    LaunchedEffect(loading) {
        if (loading) delay(LOADING_GRACE_MS)
        steady = loading
    }
    return steady
}

private const val LOADING_GRACE_MS = 250L
private const val LEAVE_GRACE_MS = 60L

/** [value], except that it keeps what it was while [hold] is set. */
@Composable
private fun <T> heldWhile(hold: Boolean, value: T): T {
    val held = remember { arrayOf<Any?>(value) }
    if (!hold) held[0] = value
    @Suppress("UNCHECKED_CAST")
    return held[0] as T
}

/** Whether the window fills a desktop-sized screen, where the HUD's fullscreen margin is wide. */
@Composable
private fun isLargeScreen(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) {
        size.width.toDp() >= LargeScreenWidth && size.height.toDp() >= LargeScreenHeight
    }
}

internal fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

/** The window's own fullscreen animation for chrome that moves with it; a snap where the window snaps. */
private fun PlayerWindow.fullscreenMarginMotion(): FiniteAnimationSpec<Dp> =
    if (animatesFullscreen) fullscreenMotion() else snap()
