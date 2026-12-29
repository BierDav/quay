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
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.scale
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
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_back
import quay.ui.resources.player_back
import quay.ui.resources.player_forward
import quay.ui.resources.player_fullscreen
import quay.ui.resources.player_leave_fullscreen
import quay.ui.resources.player_retry_in
import quay.ui.resources.player_retrying
import quay.ui.resources.player_toggle_controls
import quay.ui.resources.player_try_now
import quay.ui.resources.player_video
import quay.ui.shared.ArtworkImage
import quay.ui.shared.NextEpisodeState
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.LocalTvRemote
import quay.ui.shared.tv.RemoteMediaKey
import quay.ui.shared.tv.TvVerticalKeys
import quay.ui.shared.tv.tvShowsOwnFocus
import quay.ui.shared.tv.tvSnapScroll
import kotlin.time.Clock

private const val SEEK_STEP_MS = 10_000L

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
private val BackButtonHeight = ChipHeight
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

/** Where subtitles sit while the HUD is hidden. */
private val SubtitleRest = 48.dp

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
internal class TrafficLightLayout(metrics: TrafficLightMetrics) {
    private val margin = TopRowCenter - TrafficLightDiameter / 2
    private val zoomCircleEnd = margin + metrics.spacing * 2 + TrafficLightDiameter

    /** Distance from the window's left edge to the close button's center. */
    val firstCenter = margin + TrafficLightDiameter / 2
    val topBarStart = zoomCircleEnd + BackTitleGap - BackIconInset
}

/**
 * What the video under the HUD is to do: scale as [zoom] says, and keep its subtitles [subtitleBottom] above the
 * bottom edge, clear of the timeline while the HUD shows.
 */
class PlayerVideoFrame(val zoom: VideoZoom, val subtitleBottom: Dp)

/**
 * The player's screen, the same on every platform: the HUD with its gradients, title, morphing play button, seeker
 * and side cards over [video], which each platform draws itself (Nucleus's surface on macOS and in the browser,
 * Media3's on Android). Pointer, touch, keyboard and TV remote all drive it: the pointer brings the HUD up and a
 * click pauses; a tap shows and hides it and a double tap on either side seeks; on a TV the D-pad moves between its
 * controls. As playback starts only the title shows, over a shade in its corner, until someone reaches for the player.
 *
 * [hud] is the HUD's state ([rememberPlayerHud]), [extras] what the platform adds (picture in picture, AirPlay and
 * Cast, where the video plays while it isn't here), [next] the next episode, offered in a show's credits, and [skips]
 * the parts of the video to skip, with the tools to set them.
 * [gestureModifier] adds the host's touch gestures to the video's own (Android's brightness and volume swipes), with
 * [videoActions] as their accessibility actions beside the seeks, [overlay] draws over the HUD what those show, and the
 * HUD keeps clear of [insets] (a phone's cutouts and rounded corners).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod") // The screen's layers, as they stack.
@Composable
fun PlayerScaffold(
    playback: PlayerPlayback,
    hud: PlayerHud,
    window: PlayerWindow,
    close: () -> Unit,
    modifier: Modifier = Modifier,
    gestureModifier: Modifier = Modifier,
    videoActions: List<CustomAccessibilityAction> = emptyList(),
    next: NextEpisodeState? = null,
    skips: PlayerSkips? = null,
    extras: PlayerExtras = PlayerExtras.None,
    insets: WindowInsets = WindowInsets(0),
    processingStatus: @Composable () -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
    onBack: () -> Unit = close,
    video: @Composable (PlayerVideoFrame, Modifier) -> Unit,
) {
    val fullscreen = rememberFullscreen(window)
    val wideMargin = fullscreen.active && isLargeScreen()
    val hudMargin by animateDpAsState(
        if (wideMargin) HudMarginFullscreen else HudMarginWindowed,
        window.fullscreenMarginMotion(),
        label = "hud-margin",
    )
    val safe = symmetricInsets(insets)
    val preview by produceState(PlayerPreview(), playback) { value = playback.preview() }
    val offering = rememberOffering(playback, next, skips)
    val editing = skips?.editing == true
    LaunchedEffect(editing) { if (editing) hud.keepUp() }
    SideEffect {
        hud.editing = editing
        hud.onSought = { from, to ->
            playback.sought(from, to)
            skips?.sought(from, to)
        }
    }
    var showRemaining by remember { mutableStateOf(false) }
    val haze = rememberHazeState()
    val focus = remember { FocusRequester() }
    val tv = LocalTvMode.current
    val videoOnly = extras.videoOnly
    // On a TV, whether the remote has moved focus from the video onto one of the HUD's controls.
    var onControls by remember { mutableStateOf(false) }
    TvPanelFocus(hud)
    val enterControls = rememberEnterControls(hud)
    TvRemoteMediaKeys(hud, enterControls, close)
    // Down from the video goes straight to what there is to skip, or to the next episode in the credits. Up still opens
    // the playback controls. From the timeline alone, as left and right bring it up, both bring up the rest.
    TvVerticalKeys { event ->
        val onHud = onControls && (!hud.timelineOnly || hud.editing || hud.panel != null)
        if (onHud || videoOnly) {
            // Vertical keys handled by the D-pad also restart the HUD timer.
            if (!videoOnly) hud.keepUp()
            false
        } else if (event.key == Key.DirectionDown && offering.offer != null) {
            enterControls(hud.offerFocus)
            true
        } else {
            handleTvKey(event.key, hud, onControls = false, enterControls)
        }
    }
    PlayerHudEffects(hud, videoOnly)
    val pointerInside = rememberPointerInside(hud, window, fullscreen)
    // Each time the player shows, so its keys work at once again after it was away.
    LaunchedEffect(videoOnly) { if (!videoOnly) focus.requestFocus() }
    // A control a click or Tab focused goes away as the HUD hides or a panel opens, and focus with it: the player
    // takes it back, so its keys keep working.
    var holdsFocus by remember { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(videoOnly, holdsFocus, windowFocused) {
        if (videoOnly || holdsFocus || !windowFocused) return@LaunchedEffect
        withFrameNanos {}
        if (!holdsFocus) runCatching { focus.requestFocus() }
    }
    // Pinned while the video plays somewhere else or while the host asks, e.g. with its AirPlay menu open.
    val hostPins = extras.elsewhere != null || extras.pinsControls
    val hudPinned = hostPins || hud.pinnedBy(onControls)
    // On a TV, once the HUD times out with the remote on one of its controls, focus goes back to the video and the
    // HUD hides with it, rather than the focused control keeping it over the video.
    LaunchedEffect(tv, onControls, hud.controls) {
        if (tv && onControls && !hud.controls) runCatching { focus.requestFocus() }
    }
    // The HUD holds still through a fullscreen transition and catches up once it's over.
    val hudVisible = !videoOnly && (hudPinned || heldWhile(fullscreen.settling, hud.controls && hud.panel == null))
    val titleOnly = hud.titleOnly && !hostPins
    // Setting a skip needs the timeline and a clear view of the video, and nothing else.
    val timelineOnly = (hud.timelineOnly || hud.editing) && !hostPins
    val loading = rememberSteadyLoading(playback.loading)
    val back = playerBackHandler(
        hud,
        enabled = !videoOnly,
        onControls = { onControls },
        skips = skips,
        hudUp = { tv && !hostPins && hud.controls && !hud.titleOnly },
        toVideo = { runCatching { focus.requestFocus() } },
        close = onBack,
    )
    val backProgress = (back.transitionState as? NavigationEventTransitionState.InProgress)?.latestEvent?.progress ?: 0f
    val lights = remember(window) {
        window.takeIf {
            it.hasTrafficLights
        }?.let { TrafficLightLayout(it.trafficLightMetrics() ?: TrafficLightMetrics.Default) }
    }
    PlayerWindowChrome(window, playback.aspect ?: preview.aspect, lights, fullscreen.active)
    PlayerCursor(window, hudVisible, pointerInside.value, fullscreen.settling)
    val subtitleBottom by animateDpAsState(
        when {
            videoOnly -> 0.dp
            hudVisible && !titleOnly -> SubtitleLift + hudMargin + safe.bottom
            else -> SubtitleRest + safe.bottom
        },
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "subtitle-lift",
    )

    Box(
        modifier.fillMaxSize().clipToBounds().background(Color.Black)
            .onFocusChanged {
                holdsFocus = it.hasFocus
                onControls = tv && it.isOnChild()
            }
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                !videoOnly && handlePlayerKey(event, tv, hud, skips, onControls, enterControls, fullscreen, onBack)
            }
            .pointerHoverIcon(PointerIcon.Default),
    ) {
        // A TV's web engine can't afford the HUD's live blur: its controls sit on their plain tint there. Picture in
        // picture shows none of the HUD.
        // A native view clears its slot through to the window. An offscreen blur layer would hide it.
        val plainControls = tv || extras.nativeVideo
        Box(Modifier.fillMaxSize().hazeSourceUnless(plainControls || videoOnly, haze)) {
            // The spring that lowers the subtitles swings past its target, which is 0 as the player docks.
            video(PlayerVideoFrame(hud.zoom, subtitleBottom.coerceAtLeast(0.dp)), Modifier.fillMaxSize())
            PlayerCover(preview.coverUrl, extras.elsewhere != null, playback.showsVideo, Modifier.matchParentSize())
        }
        if (videoOnly) return@Box
        PlayerTapLayer(playback, hud, window, fullscreen, Modifier.matchParentSize(), gestureModifier, videoActions)
        CompositionLocalProvider(LocalPlayerBackdrop provides haze.takeUnless { plainControls }) {
            PlayerChrome(
                playback = playback,
                hud = hud,
                window = window,
                lights = lights,
                fullscreen = fullscreen,
                close = onBack,
                showRemaining = showRemaining,
                toggleTime = { showRemaining = !showRemaining },
                offering = offering,
                skips = skips,
                margin = hudMargin,
                safe = safe,
                wideMargin = wideMargin,
                visible = hudVisible,
                titleOnly = titleOnly,
                timelineOnly = timelineOnly,
                loading = loading,
                processingStatus = processingStatus,
                extras = extras,
                modifier = Modifier.matchParentSize(),
            )
            PlayerFeedback(hud.cue, Modifier.padding(safe.padding))
            overlay()
            PlayerOptionsDrawer(
                panel = hud.panel,
                playback = playback,
                next = next,
                skips = skips,
                zoom = hud.zoom,
                onZoom = hud::chooseZoom,
                onDismiss = hud::closePanel,
                dismissProgress = backProgress,
                modifier = Modifier.matchParentSize(),
                extras = extras,
                insets = insets,
                focus = hud.panelFocus.takeIf { tv },
            )
            // Last, so neither the HUD's scrims nor a side card's scrim dim the spinner.
            PlayerStatus(playback, loading, Modifier.align(Alignment.Center))
        }
    }
}

/**
 * A phone's insets for the player: [safeDrawing], and at the bottom at least the system's own gesture zone
 * ([systemGestures], Android's mandatory system gestures). With the system bars hidden the bottom of [safeDrawing] is
 * 0, but a swipe up from the edge still brings them back, so the timeline keeps out of its way.
 */
fun playerInsets(safeDrawing: WindowInsets, systemGestures: WindowInsets): WindowInsets =
    safeDrawing.union(systemGestures.only(WindowInsetsSides.Bottom))

/** The window's insets, as wide on the left as on the right, so the HUD stays centered on the video. */
internal class PlayerInsets(val side: Dp, val top: Dp, val bottom: Dp) {
    val padding get() = androidx.compose.foundation.layout.PaddingValues(side, top, side, bottom)
}

@Composable
private fun symmetricInsets(insets: WindowInsets): PlayerInsets {
    val padding = insets.asPaddingValues()
    val direction = LocalLayoutDirection.current
    val side = maxOf(padding.calculateLeftPadding(direction), padding.calculateRightPadding(direction))
    return PlayerInsets(side, padding.calculateTopPadding(), padding.calculateBottomPadding())
}

/**
 * The show's cover instead of black until the video has a frame of its own to show ([showsVideo]), and dimmed while
 * it plays somewhere else (picture in picture, AirPlay, Cast).
 */
@Composable
private fun PlayerCover(coverUrl: String?, elsewhere: Boolean, showsVideo: Boolean, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        elsewhere || (coverUrl != null && !showsVideo),
        modifier,
        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
        exit = fadeOut(MaterialTheme.motionScheme.slowEffectsSpec()),
    ) {
        ArtworkImage(
            coverUrl,
            contentDescription = null,
            Modifier.fillMaxSize().background(Color.Black),
            contentScale = ContentScale.Crop,
            alpha = if (elsewhere) ELSEWHERE_COVER_ALPHA else 1f,
        )
    }
}

private const val ELSEWHERE_COVER_ALPHA = 0.35f

/** Whether the pointer is over the window; the HUD shows while it moves and hides once it leaves. */
@Composable
private fun rememberPointerInside(hud: PlayerHud, window: PlayerWindow, fullscreen: FullscreenState): State<Boolean> {
    val inside = remember { mutableStateOf(true) }
    // Going in or out of fullscreen moves the window under a cursor that stays put, which reports as a
    // move. When the HUD was hidden as the transition began, the moves through it and the first one after
    // it don't bring the HUD back.
    val quiet = remember { booleanArrayOf(false) }
    LaunchedEffect(hud, fullscreen) {
        snapshotFlow { fullscreen.settling }.collect { settling -> if (settling) quiet[0] = !hud.controls }
    }
    LaunchedEffect(hud, window) {
        // The window also reports a leave when something only briefly takes the pointer, with a move right
        // after, so a leave hides the HUD unless a move follows at once.
        window.pointer.collectLatest { activity ->
            if (activity == PointerActivity.MOVED) inside.value = true
            when {
                activity == PointerActivity.LEFT -> {
                    delay(LEAVE_GRACE_MS)
                    inside.value = false
                    hud.hideNow()
                }

                quiet[0] && fullscreen.settling -> Unit

                quiet[0] -> {
                    quiet[0] = false
                    if (!hud.controls) window.hideCursorUntilMouseMoves()
                }

                else -> hud.reveal()
            }
        }
    }
    return inside
}

/**
 * Clicks on the video pause and double-clicks go fullscreen. On a touch screen a tap shows or hides the HUD instead,
 * and a double tap on either half seeks ten seconds back or on. Windowed on macOS, dragging the video moves the
 * window. [gestureModifier] adds the host's own gestures, and [hostActions] their accessibility actions: the node has
 * one list of them, so they go in with the seeks rather than in a semantics block of their own, which would replace
 * them.
 */
@Suppress("LongParameterList") // The video's gestures: the HUD's, the window's and the host's.
@Composable
private fun PlayerTapLayer(
    playback: PlayerPlayback,
    hud: PlayerHud,
    window: PlayerWindow,
    fullscreen: FullscreenState,
    modifier: Modifier = Modifier,
    gestureModifier: Modifier = Modifier,
    hostActions: List<CustomAccessibilityAction> = emptyList(),
) {
    val video = quayString(Res.string.player_video)
    val toggle = quayString(Res.string.player_toggle_controls)
    val back = quayString(Res.string.player_back)
    val forward = quayString(Res.string.player_forward)
    var touched by remember { mutableStateOf(false) }
    Box(
        modifier.semantics {
            contentDescription = video
            onClick(toggle) {
                hud.toggle()
                true
            }
            customActions = listOf(
                CustomAccessibilityAction(back) {
                    hud.seek(-SEEK_STEP_MS)
                    true
                },
                CustomAccessibilityAction(forward) {
                    hud.seek(SEEK_STEP_MS)
                    true
                },
            ) + hostActions
        }.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press) {
                        touched = event.changes.first().type == PointerType.Touch
                    }
                }
            }
        }.pointerInput(hud, window.canFullscreen) {
            detectTapGestures(
                onTap = {
                    when {
                        hud.panel != null -> hud.closePanel()
                        touched -> hud.toggle()
                        else -> playback.togglePlay()
                    }
                },
                onDoubleTap = { at ->
                    when {
                        touched -> hud.seek(if (at.x >= size.width / 2f) SEEK_STEP_MS else -SEEK_STEP_MS)
                        window.canFullscreen -> fullscreen.toggle()
                    }
                },
            )
        }.then(gestureModifier).dragsWindowAfterSlop(window, enabled = window.movable && !fullscreen.active),
    )
}

/**
 * Back (the swipe, the mouse's back button, the browser's Esc, a TV remote's Back) closes a side card, following the
 * swipe as it goes, or gives up a skip being set ([skips]), then on a TV takes focus from the HUD's controls back to
 * the video ([toVideo]) and hides the HUD while it is up over the video ([hudUp], as OK on the video brings it up to
 * pause), and otherwise closes the player; never the screens underneath. [onControls] says whether a HUD control has a
 * TV remote's focus. While only the title shows, as playback starts, Back closes at once.
 */
@Composable
private fun playerBackHandler(
    hud: PlayerHud,
    enabled: Boolean,
    onControls: () -> Boolean,
    skips: PlayerSkips?,
    hudUp: () -> Boolean,
    toVideo: () -> Unit,
    close: () -> Unit,
) = rememberNavigationEventState(NavigationEventInfo.None).also { back ->
    NavigationBackHandler(
        back,
        isBackEnabled = enabled,
        onBackCompleted = {
            when {
                hud.panel != null -> hud.closePanel()

                skips?.editing == true -> {
                    skips.discard()
                    hud.keepUp()
                }

                onControls() -> {
                    toVideo()
                    hud.hideNow()
                }

                hudUp() -> hud.hideNow()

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
    hud: PlayerHud,
    skips: PlayerSkips?,
    onControls: Boolean,
    enterControls: (FocusRequester) -> Unit,
    fullscreen: FullscreenState,
    close: () -> Unit,
): Boolean = event.type == KeyEventType.KeyDown && if (tv) {
    handleTvKey(event.key, hud, onControls, enterControls)
} else {
    handleKey(event.key, event.isMetaPressed, hud, skips, fullscreen, close)
}

/**
 * The remote on a TV, while the video has focus: OK plays and pauses, up or down bring the HUD up with focus on its
 * play button, from where the D-pad reaches every control. Left and right move along the video at once, bringing up
 * only the timeline with its pictures, and focus with it, so they keep moving. While a control has focus the keys are
 * the control's and the D-pad's; Back returns to the video.
 */
private fun handleTvKey(
    key: Key,
    hud: PlayerHud,
    onControls: Boolean,
    enterControls: (FocusRequester) -> Unit,
): Boolean {
    if (onControls) {
        hud.keepUp()
        return false
    }
    when (key) {
        Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar -> {
            hud.playback.togglePlay()
            hud.reveal()
        }

        Key.DirectionLeft, Key.DirectionRight -> {
            hud.stepSeeker(forward = key == Key.DirectionRight)
            enterControls(hud.seeker.focus)
        }

        Key.DirectionUp, Key.DirectionDown -> enterControls(hud.controlsFocus)

        else -> return false
    }
    return true
}

/**
 * Shows the HUD, only the timeline of it for the seeker, and, once it is laid out, moves focus onto one of its
 * controls: the play button, the seeker or what the timeline offers (or its first control without them, while the video
 * loads).
 */
@Composable
private fun rememberEnterControls(hud: PlayerHud): (FocusRequester) -> Unit {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    return remember(hud, scope, focusManager) {
        { target ->
            if (target === hud.seeker.focus) hud.revealTimeline() else hud.reveal()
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
private fun TvPanelFocus(hud: PlayerHud) {
    if (!LocalTvMode.current) return
    var opened by remember { mutableStateOf<PlayerPanel?>(null) }
    LaunchedEffect(hud, hud.panel) {
        val panel = hud.panel
        val previous = opened
        opened = panel
        // The card, or the HUD around the opener, may only be composed in the next frames.
        withFrameNanos {}
        withFrameNanos {}
        if (panel != null) {
            runCatching { hud.panelFocus.requestFocus(FocusDirection.Enter) }
        } else if (previous != null) {
            runCatching { hud.panelOpeners.getValue(previous).requestFocus() }
        }
    }
}

/**
 * The remote's media keys (a TV's, or a phone's headset and keyboard) play, pause and stop while the player shows. On
 * a TV rewind and fast-forward move the seeker, as the D-pad's left and right do on it, and put focus there;
 * elsewhere they seek ten seconds.
 */
@Composable
private fun TvRemoteMediaKeys(hud: PlayerHud, enterControls: (FocusRequester) -> Unit, close: () -> Unit) {
    val remote = LocalTvRemote.current ?: return
    val tv = LocalTvMode.current
    val latestClose by rememberUpdatedState(close)
    val latestEnter by rememberUpdatedState(enterControls)
    LaunchedEffect(remote, hud, tv) {
        remote.mediaKeys.collect { key ->
            val seek = key == RemoteMediaKey.REWIND || key == RemoteMediaKey.FAST_FORWARD
            when {
                seek && !tv -> hud.seek(if (key == RemoteMediaKey.FAST_FORWARD) SEEK_STEP_MS else -SEEK_STEP_MS)

                seek -> {
                    hud.media(key, latestClose)
                    latestEnter(hud.seeker.focus)
                }

                else -> hud.media(key, latestClose)
            }
        }
    }
}

private fun handleKey(
    key: Key,
    meta: Boolean,
    hud: PlayerHud,
    skips: PlayerSkips?,
    fullscreen: FullscreenState,
    close: () -> Unit,
): Boolean {
    if (meta) return false
    when (key) {
        Key.Spacebar, Key.K -> hud.playback.togglePlay()
        Key.DirectionLeft, Key.J -> hud.seek(-SEEK_STEP_MS)
        Key.DirectionRight, Key.L -> hud.seek(SEEK_STEP_MS)
        Key.DirectionUp -> hud.changeVolume(.1f)
        Key.DirectionDown -> hud.changeVolume(-.1f)
        Key.M -> hud.toggleMute()
        Key.F -> if (fullscreen.canToggle) fullscreen.toggle() else return false
        Key.Escape -> closeTopmost(hud, skips, close)
        else -> return skips != null && handleSkipKey(key, skips)
    }
    return true
}

/** I and O mark where a skip starts and ends, as in every video editor. */
private fun handleSkipKey(key: Key, skips: PlayerSkips): Boolean {
    when {
        key == Key.I && skips.tools == true -> skips.markStart()
        key == Key.O && skips.editing -> skips.markEnd()
        else -> return false
    }
    return true
}

/** Closes what is on top: a side card, else a skip being set, else the player. */
private fun closeTopmost(hud: PlayerHud, skips: PlayerSkips?, close: () -> Unit) = when {
    hud.panel != null -> hud.closePanel()
    skips?.editing == true -> skips.discard()
    else -> close()
}

@Suppress("LongParameterList", "LongMethod") // The HUD's parts, each animated in and out on its own.
@Composable
private fun PlayerChrome(
    playback: PlayerPlayback,
    hud: PlayerHud,
    window: PlayerWindow,
    lights: TrafficLightLayout?,
    fullscreen: FullscreenState,
    close: () -> Unit,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    offering: PlayerOffering,
    skips: PlayerSkips?,
    margin: Dp,
    safe: PlayerInsets,
    wideMargin: Boolean,
    visible: Boolean,
    titleOnly: Boolean,
    timelineOnly: Boolean,
    loading: Boolean,
    processingStatus: @Composable () -> Unit,
    extras: PlayerExtras,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val effects = motion.fastEffectsSpec<Float>()
    val slide = motion.fastSpatialSpec<IntOffset>()
    val timeline = visible && !titleOnly
    val full = timeline && !timelineOnly
    val title = remember { TitleBlock() }
    Box(modifier) {
        Scrims(visible, titleOnly, timelineOnly, title)
        AnimatedVisibility(
            if (titleOnly) visible else full,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(effects) + slideInVertically(slide) { -it / 6 },
            exit = fadeOut(effects) + slideOutVertically(slide) { -it / 6 },
        ) {
            if (lights != null) TrafficLightsFollow(transition, window, lights)
            Column(horizontalAlignment = Alignment.End) {
                PlayerTopBar(
                    playback,
                    hud,
                    window,
                    lights,
                    fullscreen,
                    margin,
                    safe,
                    wideMargin,
                    titleOnly,
                    close,
                    extras,
                    title,
                )
                if (!titleOnly) {
                    Box(Modifier.padding(horizontal = margin + safe.side)) { processingStatus() }
                }
            }
        }
        if (!loading) {
            val shows = timeline && playButtonShows(playback, hud, skips, timelineOnly)
            ChromePlayButton(playback, hud, shows, extras.elsewhere)
        }
        ChromeError(playback)
        val rowBottom = margin + safe.bottom + TimeRowLift
        var offerWidth by remember { mutableIntStateOf(0) }
        val showsOffer = offering.offer != null && (timeline || (offering.fresh && hud.panel == null))
        AnimatedVisibility(
            timeline,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(effects) + slideInVertically(slide) { it / 6 },
            exit = fadeOut(effects) + slideOutVertically(slide) { it / 6 },
        ) {
            Timeline(
                playback,
                hud,
                showRemaining = showRemaining,
                toggleTime = {
                    toggleTime()
                    hud.keepUp()
                },
                skips = skips,
                reserved = if (showsOffer) with(LocalDensity.current) { offerWidth.toDp() } + ChipGap else 0.dp,
                modifier = Modifier.fillMaxWidth()
                    .dragsWindow(window, enabled = window.movable && !fullscreen.active)
                    .padding(
                        start = margin + safe.side,
                        end = margin + safe.side,
                        top = 10.dp,
                        bottom = margin + safe.bottom,
                    ),
            )
        }
        ChromeSeekStrip(playback, hud, visible = timeline, bottom = rowBottom + ChipHeight + PreviewGap)
        ChromeOffer(
            offering.offer.takeIf { showsOffer },
            hud,
            onSkip = { skips?.skip() },
            onWidth = { offerWidth = it },
            Modifier.padding(end = margin + safe.side, bottom = rowBottom),
        )
    }
}

/**
 * Whether the play button is to show with the timeline: not with it alone ([timelineOnly]) unless a skip is being set,
 * and out of the way while that is tried out, or while a finger moves along the video's pictures.
 */
private fun playButtonShows(
    playback: PlayerPlayback,
    hud: PlayerHud,
    skips: PlayerSkips?,
    timelineOnly: Boolean,
): Boolean {
    val busy = skips?.tryingOut == true || (hud.scrubbing && playback.thumbnails != null)
    return !busy && (!timelineOnly || hud.editing)
}

/**
 * The play button, or the pause it morphs into, in the middle of the video, with where the video plays while that is
 * [elsewhere] below it. While playback fails it neither loads nor plays: the button stays, over the error card.
 */
@Composable
private fun BoxScope.ChromePlayButton(
    playback: PlayerPlayback,
    hud: PlayerHud,
    visible: Boolean,
    elsewhere: PlayerElsewhere?,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible || playback.error != null,
        modifier = Modifier.align(Alignment.Center),
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = .87f),
        exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = .94f),
    ) {
        PlayPauseButton(
            elsewhere?.playing ?: playback.status.showsPause,
            onToggle = {
                (elsewhere?.togglePlay ?: playback::togglePlay)()
                hud.reveal()
            },
            modifier = Modifier.chromeHover(hud).pointerHoverIcon(PointerIcon.Hand).focusRequester(hud.controlsFocus),
        )
    }
    if (playback.error == null && elsewhere != null) {
        ElsewhereBadge(elsewhere, Modifier.align(Alignment.Center).belowPlayButton())
    }
}

/** Why playback failed, while it does. */
@Composable
private fun BoxScope.ChromeError(playback: PlayerPlayback) {
    val motion = MaterialTheme.motionScheme
    val error = playback.error
    // Kept through the card's exit, when the error is already gone.
    val shownError = heldWhile(error == null, error)
    AnimatedVisibility(
        error != null,
        modifier = Modifier.align(Alignment.Center).belowPlayButton(),
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = .94f),
        exit = fadeOut(motion.fastEffectsSpec()),
    ) {
        PlayerErrorCard(shownError.orEmpty(), playback.retryAtMs, retryNow = playback::load)
    }
}

/** The film a TV remote moves along, [bottom] above the edge, while the [visible] timeline's thumb is ahead. */
@Composable
private fun BoxScope.ChromeSeekStrip(playback: PlayerPlayback, hud: PlayerHud, visible: Boolean, bottom: Dp) {
    val thumbnails = playback.thumbnails
    if (!LocalTvMode.current || thumbnails == null) return
    TvSeekStrip(
        visible = visible && hud.seeker.pendingMs != null,
        centerMs = hud.seeker.pendingMs ?: playback.positionMs,
        stepMs = hud.seeker.stepMs,
        durationMs = playback.durationMs,
        thumbnails = thumbnails,
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = bottom),
    )
}

/**
 * The button for [offer], if there is one, in a layer of its own but exactly where it stands in the timeline's row:
 * it is there before the HUD when something to skip starts, and must not move away from the pointer that brings the
 * HUD up on its way to it. [onWidth] learns how much of the row it takes.
 */
@Composable
private fun BoxScope.ChromeOffer(
    offer: PlayerOffer?,
    hud: PlayerHud,
    onSkip: () -> Unit,
    onWidth: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    // Kept while it fades out.
    val last = heldWhile(offer == null, offer)
    AnimatedVisibility(
        offer != null,
        modifier = Modifier.align(Alignment.BottomEnd).then(modifier),
        enter = fadeIn(effects),
        exit = fadeOut(effects),
    ) {
        if (last != null) {
            OfferButton(
                last,
                onSkip = {
                    onSkip()
                    hud.keepUp()
                },
                Modifier.onSizeChanged { onWidth(it.width) }.chromeHover(hud)
                    .focusProperties { right = FocusRequester.Cancel }
                    .focusRequester(hud.offerFocus),
            )
        }
    }
}

/** How far above the HUD's bottom margin the timeline's row of chips stands: over the seeker, by the fixed gap. */
private val TimeRowLift = SeekerInset + SeekLineHeight + HudMarginWindowed

/** Between the timeline's row and the pictures above it. */
private val PreviewGap = 12.dp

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

/** Where the back button and title end, in the player's coordinates, so the corner's shade can reach past them. */
@Stable
private class TitleBlock {
    var end by mutableFloatStateOf(0f)
    var bottom by mutableFloatStateOf(0f)
}

/**
 * The shades that keep the HUD readable on any video: along the top and the bottom while the whole HUD shows, along the
 * bottom alone under the timeline, and while only the title does, in its corner, reaching past the title however long
 * it is and however big the screen.
 */
@Composable
private fun BoxScope.Scrims(visible: Boolean, titleOnly: Boolean, timelineOnly: Boolean, title: TitleBlock) {
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val edge = Color.Black.copy(alpha = .74f)
    val middle = Color.Black.copy(alpha = .28f)
    AnimatedVisibility(
        visible && titleOnly,
        Modifier.matchParentSize(),
        enter = fadeIn(effects),
        exit = fadeOut(effects),
    ) {
        Box(Modifier.fillMaxSize().drawBehind { drawTitleShade(title) })
    }
    AnimatedVisibility(
        visible && !titleOnly && !timelineOnly,
        Modifier.align(Alignment.TopStart).fillMaxWidth().fillMaxHeight(.32f),
        enter = fadeIn(effects),
        exit = fadeOut(effects),
    ) {
        Box(Modifier.background(Brush.verticalGradient(0f to edge, .49f to middle, 1f to Color.Transparent)))
    }
    AnimatedVisibility(
        visible && !titleOnly,
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(.38f),
        enter = fadeIn(effects),
        exit = fadeOut(effects),
    ) {
        Box(Modifier.background(Brush.verticalGradient(0f to Color.Transparent, .51f to middle, 1f to edge)))
    }
}

/**
 * The title's shade: an ellipse from the top start corner, as wide as most of the screen or well past the title's
 * end, and as tall as a third of it or well below the title, so it grows with the screen and the title alike.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTitleShade(title: TitleBlock) {
    val radiusX = maxOf(size.width * TITLE_SHADE_WIDTH, title.end * TITLE_SHADE_REACH)
    val radiusY = maxOf(size.height * TITLE_SHADE_HEIGHT, title.bottom * TITLE_SHADE_REACH)
    val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
    val corner = Offset(if (rtl) size.width else 0f, 0f)
    // A circle of radiusY, stretched sideways into the ellipse.
    scale(scaleX = radiusX / radiusY, scaleY = 1f, pivot = corner) {
        drawRect(
            Brush.radialGradient(
                0f to Color.Black.copy(alpha = .78f),
                .5f to Color.Black.copy(alpha = .42f),
                1f to Color.Transparent,
                center = corner,
                radius = radiusY,
            ),
            topLeft = Offset(corner.x - radiusY, 0f),
            size = Size(radiusY * 2, radiusY),
        )
    }
}

private const val TITLE_SHADE_WIDTH = .62f
private const val TITLE_SHADE_HEIGHT = .34f
private const val TITLE_SHADE_REACH = 1.6f

@Composable
private fun Modifier.chromeHover(hud: PlayerHud): Modifier {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    if (hovered) {
        DisposableEffect(hud) {
            hud.hoveredParts++
            onDispose { hud.hoveredParts-- }
        }
    }
    return hoverable(source)
}

@Suppress("LongParameterList") // The top bar sits where the window, its insets and the traffic lights leave room.
@Composable
private fun PlayerTopBar(
    playback: PlayerPlayback,
    hud: PlayerHud,
    window: PlayerWindow,
    lights: TrafficLightLayout?,
    fullscreen: FullscreenState,
    margin: Dp,
    safe: PlayerInsets,
    wideMargin: Boolean,
    titleOnly: Boolean,
    close: () -> Unit,
    extras: PlayerExtras,
    title: TitleBlock,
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
    // On a TV, while only the title shows, as playback starts, the remote can't land on Back: the video keeps focus,
    // so the remote's first press brings up the controls rather than a focused Back.
    val remote = if (LocalTvMode.current) Modifier.focusProperties { canFocus = !titleOnly } else Modifier
    Row(
        // The whole strip, padding included, moves the window; the buttons claim their own presses.
        modifier = modifier.fillMaxWidth().chromeHover(hud)
            .dragsWindow(window, enabled = window.movable && !fullscreen.active)
            .padding(
                start = start + safe.side,
                end = margin - IconButtonInset + safe.side,
                top = margin - IconButtonInset + safe.top,
                bottom = TopBarBottom,
            )
            .heightIn(min = TopRowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            PlayerBackButton(
                playback.title,
                playback.episode,
                close,
                remote.onGloballyPositioned {
                    val bounds = it.boundsInRoot()
                    title.end = bounds.right
                    title.bottom = bounds.bottom
                },
            )
        }
        AnimatedVisibility(!titleOnly, enter = fadeIn(), exit = fadeOut()) {
            Row(verticalAlignment = Alignment.CenterVertically) { PlayerTopBarButtons(hud, window, fullscreen, extras) }
        }
    }
}

/** The top bar's buttons after the title: Connect and the host's (not on a TV), the panels, and full screen. */
@Composable
private fun RowScope.PlayerTopBarButtons(
    hud: PlayerHud,
    window: PlayerWindow,
    fullscreen: FullscreenState,
    extras: PlayerExtras,
) {
    // A TV is where the video plays, already full screen: none of the ways to play it elsewhere or bigger.
    val tv = LocalTvMode.current
    if (extras.hasConnect && !tv) {
        PlayerIconButton(
            extras.connectIcon,
            quayString(PlayerPanel.CONNECT.title),
            { hud.openPanel(PlayerPanel.CONNECT) },
            Modifier.focusRequester(hud.panelOpeners.getValue(PlayerPanel.CONNECT)),
        )
    }
    if (!tv) with(extras) { Actions() }
    PlayerIconButton(
        Icons.Rounded.ClosedCaption,
        quayString(PlayerPanel.TRACKS.title),
        { hud.openPanel(PlayerPanel.TRACKS) },
        Modifier.focusRequester(hud.panelOpeners.getValue(PlayerPanel.TRACKS)),
    )
    PlayerIconButton(
        Icons.Rounded.Settings,
        quayString(PlayerPanel.SETTINGS.title),
        { hud.openPanel(PlayerPanel.SETTINGS) },
        Modifier.focusRequester(hud.panelOpeners.getValue(PlayerPanel.SETTINGS)),
    )
    if (window.canFullscreen && !tv) {
        PlayerIconButton(
            if (fullscreen.active) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
            quayString(if (fullscreen.active) Res.string.player_leave_fullscreen else Res.string.player_fullscreen),
            fullscreen::toggle,
        )
    }
}

/**
 * The time with the skip tools after it ([skips], if the profile turned them on), leaving [reserved] at the row's end
 * for what there is to skip, and the seeker below. While a skip is set, the film above them shows what it takes out.
 */
@Composable
private fun Timeline(
    playback: PlayerPlayback,
    hud: PlayerHud,
    showRemaining: Boolean,
    toggleTime: () -> Unit,
    skips: PlayerSkips?,
    reserved: Dp,
    modifier: Modifier = Modifier,
) {
    // On a TV the time is where the remote has moved the seeker to, until the video gets there.
    val position = hud.seeker.pendingMs ?: playback.positionMs
    val duration = playback.durationMs
    val tv = LocalTvMode.current
    val thumbnails = playback.thumbnails
    val draft = skips?.draft
    val window = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.toSize().toDpSize() }
    Column(modifier.chromeHover(hud)) {
        skips?.note?.let { SkipNotePill(it, Modifier.padding(bottom = PreviewGap)) }
        if (draft?.endMs != null && thumbnails != null) {
            val height = if (window.height < CompactHeight) FilmHeightCompact else FilmHeight
            SkipFilm(draft.startMs, draft.endMs, thumbnails, height, Modifier.padding(bottom = PreviewGap))
        }
        // A full-width focus group would catch Down from Play even with only the time at the far left.
        val tools = skips?.takeIf { it.tools == true && duration > 0 }
        val row = Modifier.fillMaxWidth().padding(end = reserved)
        val actions = if (tools == null) {
            row
        } else {
            val scroll = rememberScrollState()
            row.keepsRemoteInRow(offersMore = reserved > 0.dp)
                .tvSnapScroll(scroll, Orientation.Horizontal).horizontalScroll(scroll)
        }
        Row(
            actions,
            horizontalArrangement = Arrangement.spacedBy(if (draft != null) 4.dp else ChipGap),
        ) {
            TimePill(position, duration, showRemaining, toggleTime)
            if (tools != null) SkipTools(tools, window.width)
        }
        // The same gap however wide the HUD's margins grow.
        Spacer(Modifier.height(HudMarginWindowed))
        PlayerSeeker(
            positionMs = playback.positionMs,
            durationMs = duration,
            onSeek = hud::seekTo,
            onScrub = { active ->
                hud.scrubbing = active
                if (!active) hud.keepUp()
            },
            modifier = Modifier.padding(start = SeekerInset, end = SeekerInset, bottom = SeekerInset),
            loadedMs = playback.loadedMs,
            thumbnails = thumbnails,
            previewLift = HudMarginWindowed + ChipHeight + PreviewGap,
            previewHeight = previewHeight(window.height, hud.scrubbing),
            skipMs = draft?.run { startMs..(endMs ?: position).coerceAtLeast(startMs) },
            tv = hud.seeker.takeIf { tv },
            onPress = {
                playback.togglePlay()
                hud.reveal()
            },
        )
    }
}

/**
 * Left and right on a remote stay in the timeline's row, rather than jump from its ends to the buttons at the top;
 * right goes on to what is offered at its end, if anything is ([offersMore]).
 */
private fun Modifier.keepsRemoteInRow(offersMore: Boolean): Modifier = focusProperties {
    onExit = {
        val leaves = requestedFocusDirection == FocusDirection.Left ||
            (requestedFocusDirection == FocusDirection.Right && !offersMore)
        if (leaves) cancelFocusChange()
    }
}.focusGroup()

/**
 * How tall the seeker's preview is in a window [height] tall: what fits below the play button, which steps aside while
 * the user is [scrubbing].
 */
private fun previewHeight(height: Dp, scrubbing: Boolean): Dp {
    val below = HudMarginWindowed + TimeRowLift + ChipHeight + PreviewGap
    val room = if (scrubbing) height * .36f else height / 2 - PlayPauseSize / 2 - below - PreviewGap
    return room.coerceIn(56.dp, 135.dp)
}

/** Below this height the film is smaller. */
private val CompactHeight = 480.dp
private val FilmHeight = 72.dp
private val FilmHeightCompact = 52.dp

@Composable
private fun TimePill(
    position: Long,
    duration: Long,
    remaining: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassChip(onClick = onToggle, modifier = modifier.widthIn(min = 120.dp)) { ink ->
        val shown = if (remaining) "−" + timestamp(duration - position + 999) else timestamp(position)
        Text(
            text = shown + " / " + timestamp(duration),
            color = ink,
            // Ticking from 01:01 to 01:02 must not move the tools beside the time.
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
        )
    }
}

/**
 * The back arrow and the [title] (with the [episode]) as one button, its glass pill showing on hover like the icon
 * buttons', and filling around both when it has focus.
 */
@Composable
private fun PlayerBackButton(title: String, episode: String?, click: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val fill = focusFill(source)
    val ink = inkOver(fill)
    val back = quayString(Res.string.action_back)
    Box(
        modifier.height(BackButtonHeight)
            .pointerHoverIcon(PointerIcon.Hand)
            .tvShowsOwnFocus()
            .clickable(source, indication = null, role = Role.Button, onClickLabel = back, onClick = click),
        contentAlignment = Alignment.CenterStart,
    ) {
        HoverGlass(source, CircleShape, fill, Modifier.matchParentSize())
        Row(
            Modifier.padding(start = BackIconInset, end = BackButtonEnd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = back, tint = ink)
            Text(
                buildAnnotatedString {
                    append(title)
                    episode?.let {
                        withStyle(SpanStyle(color = ink.copy(alpha = 0.72f), fontWeight = FontWeight.Normal)) {
                            append(" · $it")
                        }
                    }
                },
                color = ink,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = BackTitleGap),
            )
        }
    }
}

/**
 * An icon in a 48 dp target whose 40 dp glass circle shows on hover and fills when it has focus: the player's top-bar
 * button.
 */
@Composable
fun PlayerIconButton(icon: ImageVector, label: String, click: () -> Unit, modifier: Modifier = Modifier) {
    PlayerIconButton(label, click, modifier) { Icon(icon, contentDescription = null, tint = PlayerIconInk) }
}

/** [PlayerIconButton] around an icon the host draws itself, in [PlayerIconInk], which turns dark on the focus fill. */
@Composable
fun PlayerIconButton(label: String, click: () -> Unit, modifier: Modifier = Modifier, icon: @Composable () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val fill = focusFill(source)
    Box(
        modifier.size(IconButtonTarget)
            .pointerHoverIcon(PointerIcon.Hand)
            .tvShowsOwnFocus()
            .clickable(source, indication = null, role = Role.Button, onClickLabel = label, onClick = click)
            .semantics(mergeDescendants = true) { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        HoverGlass(source, CircleShape, fill, Modifier.size(BackButtonHeight))
        CompositionLocalProvider(LocalPlayerIconInk provides inkOver(fill)) { icon() }
    }
}

/** The color of the player's icons and text; on a focused button's fill, dark. */
val PlayerIconInk: Color @Composable get() = LocalPlayerIconInk.current

@Suppress("CompositionLocalAllowlist") // A host's icon in a player button follows the button's focus.
private val LocalPlayerIconInk = staticCompositionLocalOf { playerInk }

/**
 * The play button's glass, faded in while the pointer is on the button [source] belongs to, and the ink filling it
 * [fill] of the way while the button has focus.
 */
@Composable
private fun HoverGlass(source: InteractionSource, shape: Shape, fill: Float, modifier: Modifier = Modifier) {
    val hovered by source.collectIsHoveredAsState()
    val opacity by animateFloatAsState(
        if (hovered) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "hover-glass",
    )
    if (opacity <= 0f && fill <= 0f) return
    Box(modifier) {
        if (opacity > 0f) Box(Modifier.matchParentSize().graphicsLayer { alpha = opacity }.playerBackdrop(shape))
        if (fill > 0f) Box(Modifier.matchParentSize().graphicsLayer { alpha = fill }.clip(shape).background(playerInk))
    }
}

@Composable
private fun PlayerStatus(playback: PlayerPlayback, loading: Boolean, modifier: Modifier = Modifier) {
    if (loading && playback.error == null) CircularProgressIndicator(modifier = modifier, color = playerInk)
}

/**
 * Says why playback stopped, in a card under the play button, and when it tries again: counting down to the next try
 * ([retryAt], in epoch milliseconds), or spinning while one runs. The player never gives up on its own; Try now
 * ([retryNow]) doesn't wait. A TV remote's play button does the same, so the card takes no focus there.
 */
@Composable
private fun PlayerErrorCard(message: String, retryAt: Long?, retryNow: () -> Unit, modifier: Modifier = Modifier) {
    val tv = LocalTvMode.current
    val secondsLeft by produceState(retryAt?.let(::secondsUntil), retryAt) {
        while (retryAt != null) {
            value = secondsUntil(retryAt)
            delay(COUNTDOWN_TICK_MS)
        }
        value = null
    }
    val left = secondsLeft
    val status = if (retryAt == null ||
        left == null
    ) {
        quayString(Res.string.player_retrying)
    } else {
        quayString(Res.string.player_retry_in, left)
    }
    Row(
        modifier.widthIn(max = ErrorCardMaxWidth)
            .playerBackdrop(RoundedCornerShape(20.dp), playerShade)
            .padding(start = 16.dp, end = if (tv) 20.dp else 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            if (retryAt == null) {
                CircularProgressIndicator(Modifier.size(20.dp), color = playerInk, strokeWidth = 2.dp)
            } else {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = playerInk)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f, fill = false)) {
            Text(message, color = playerInk, style = MaterialTheme.typography.titleSmall)
            Text(status, color = playerInk.copy(alpha = 0.72f), style = MaterialTheme.typography.bodySmall)
        }
        if (!tv) {
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier.height(BackButtonHeight)
                    .playerBackdrop(CircleShape)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable(role = Role.Button, onClick = retryNow)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    quayString(Res.string.player_try_now),
                    color = playerInk,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

private fun secondsUntil(atMs: Long): Long = ((atMs - nowMillis() + 999) / 1_000).coerceAtLeast(1)

private const val COUNTDOWN_TICK_MS = 250L
private val ErrorCardMaxWidth = 440.dp

/** Movie-shaped window, title bar and traffic lights while the player is open windowed; undone on close. */
@Composable
private fun PlayerWindowChrome(window: PlayerWindow, aspect: Float?, lights: TrafficLightLayout?, fullscreen: Boolean) {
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
        Text(elsewhere.label(), color = playerInk, style = MaterialTheme.typography.labelLarge)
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
internal fun <T> heldWhile(hold: Boolean, value: T): T {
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
