package quay.ui.shared.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.HeroItemDTO
import quay.data.sync.ProfileSyncStore
import quay.player.PreviewPlayerSurface
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.hero_explore
import quay.ui.resources.hero_more
import quay.ui.resources.hero_next
import quay.ui.resources.hero_previous
import quay.ui.shared.ArtworkImage
import quay.ui.shared.LocalPageSettled
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.connect.SCROLL_IDLE_MS
import quay.ui.shared.connect.scrolled
import quay.ui.shared.connect.wheelStep
import quay.ui.shared.pagePadding
import quay.ui.shared.pageSides
import quay.ui.shared.tmdbArtworkUrl
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.tvInitialFocus
import quay.ui.shared.tv.tvPageTop
import quay.ui.shared.tv.tvPlayerOpen
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

private const val PREVIEW_SETTLE_DELAY_MS = 1_200L
private const val STATIC_ADVANCE_MS = 9_000L
private const val PREVIEW_ADVANCE_MS = 28_000L
private const val ADVANCE_ANIMATION_MS = 1_100

/** Fraction of the hero width a backdrop drifts sideways while swapping. */
private const val BACKDROP_DRIFT = 0.08f

/** Virtual pages per featured title, so the carousel wraps in both directions without a visible jump. */
private const val LOOP_FACTOR = 2_000

/** How far (per stagger step) an outgoing or incoming hero component travels sideways during a swap. */
private val SwapTravel = 48.dp

internal const val HOME_HERO_TAG = "home-hero"
internal const val HERO_WATCH_TAG = "hero-watch"
internal const val HERO_MORE_TAG = "hero-more"

/**
 * The home hero's height: tall enough to give the artwork most of a phone's screen, but never taller than the
 * [viewport] (a phone on its side), so the copy and buttons at its bottom stay on screen.
 */
internal fun homeHeroHeight(wide: Boolean, viewport: Dp): Dp =
    minOf(if (wide) 640.dp else 600.dp, viewport).coerceAtLeast(MIN_HERO_HEIGHT)

private val MIN_HERO_HEIGHT = 360.dp

/**
 * Home hero with the title detail screen's layout: scrimmed artwork, title logo, ratings, copy, and a Continue or
 * Start watching pill with More beside it. Swiping does not slide whole slides; each page stays pinned and its
 * parts (backdrop, logo, ratings, copy, actions) swap individually, moving left or right in step with the gesture.
 */
@Composable
internal fun HomeHeroCarousel(
    items: List<HeroItemDTO>,
    heroVisible: Boolean,
    wideLayout: Boolean,
    height: Dp,
    horizontalPadding: Dp,
    platform: QuayPlatformBridge,
    store: ProfileSyncStore?,
    onOpenDetails: (HeroItemDTO) -> Unit,
    onPlayPreviewTitle: (HeroItemDTO) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = items.size
    if (count == 0) return
    key(count) {
        val pageCount = if (count > 1) count * LOOP_FACTOR else 1
        val pagerState = rememberPagerState(initialPage = if (count > 1) count * (LOOP_FACTOR / 2) else 0) {
            pageCount
        }
        HeroPager(
            items = items,
            pagerState = pagerState,
            heroVisible = heroVisible,
            wideLayout = wideLayout,
            height = height,
            horizontalPadding = horizontalPadding,
            platform = platform,
            store = store,
            onOpenDetails = onOpenDetails,
            onPlayPreviewTitle = onPlayPreviewTitle,
            modifier = modifier,
        )
    }
}

/** Which hero page has its card menu open, if any. */
@Stable
private class HeroMenus {
    var page by mutableStateOf<Int?>(null)
        private set

    fun report(page: Int, open: Boolean) {
        if (open) {
            this.page = page
        } else if (this.page == page) {
            this.page = null
        }
    }
}

/** Settles an advance already sliding when the hero stops being [visible] or a page's menu opens. */
@Composable
private fun FinishSlideWhenHidden(pagerState: PagerState, visible: Boolean, menuPage: Int?) {
    LaunchedEffect(visible) {
        if (!visible && pagerState.isScrollInProgress) pagerState.scrollToPage(pagerState.targetPage)
    }
    // A slide already under way when a page's menu opens stops on that page, so the menu's card stays put.
    LaunchedEffect(menuPage) {
        if (menuPage != null && pagerState.isScrollInProgress) pagerState.scrollToPage(menuPage)
    }
}

@Suppress("LongMethod")
@Composable
internal fun HeroPager(
    items: List<HeroItemDTO>,
    pagerState: PagerState,
    heroVisible: Boolean,
    wideLayout: Boolean,
    height: Dp,
    horizontalPadding: Dp,
    platform: QuayPlatformBridge,
    store: ProfileSyncStore?,
    onOpenDetails: (HeroItemDTO) -> Unit,
    onPlayPreviewTitle: (HeroItemDTO) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = items.size
    val scope = rememberCoroutineScope()
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    // Covered by another page, the hero stays composed but neither previews nor turns.
    val visible = heroVisible && resumed && LocalPageSettled.current
    // A page's open menu holds the hero still, so an advance never moves or disposes the menu's anchor.
    val menus = remember { HeroMenus() }
    val turning = visible && menus.page == null
    // On a TV the hero holds still while the remote's focus is on one of its buttons, which a turn would take away.
    val tv = LocalTvMode.current
    var focusInside by remember { mutableStateOf(false) }
    val autoTurning = heroTurns(turning, tv, focusInside)
    val scrim = if (wideLayout) HeroScrim.WIDE else HeroScrim.NARROW_OVERLAY
    // Only a visible hero turns: an arrow still showing while another page slides over Home does nothing.
    val goTo: (Int) -> Unit = { page ->
        if (turning) {
            scope.launch {
                pagerState.animateScrollToPage(
                    page,
                    animationSpec = tween(ADVANCE_ANIMATION_MS, easing = FastOutSlowInEasing),
                )
            }
        }
    }

    FinishSlideWhenHidden(pagerState, visible, menus.page)
    val turn by rememberUpdatedState { pages: Int -> goTo(pagerState.currentPage + pages) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    // Gently cycle featured titles while idle and visible; pause when dragging or scrolled away.
    LaunchedEffect(pagerState.settledPage, pagerState.isScrollInProgress, autoTurning, items) {
        if (!autoTurning || count <= 1 || pagerState.isScrollInProgress) return@LaunchedEffect
        val current = items[pagerState.settledPage % count]
        delay(if (current.previewVideoId != null) PREVIEW_ADVANCE_MS else STATIC_ADVANCE_MS)
        // Launched outside this effect: the animation flips isScrollInProgress, which restarts the effect.
        goTo(pagerState.settledPage + 1)
    }

    Box(
        modifier = modifier.fillMaxWidth().height(height).clipToBounds().testTag(HOME_HERO_TAG).tvPageTop()
            .onFocusChanged { focusInside = it.hasFocus }
            .then(if (count > 1) Modifier.wheelTurns(pagerState, rtl) { turn(it) } else Modifier),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            key = { it },
        ) { page ->
            val item = items[page % count]
            val offset = { pagerState.getOffsetDistanceInPages(page) }
            HeroPage(
                item = item,
                watch = rememberHeroWatch(store, item),
                offset = offset,
                active = visible && pagerState.canPreview(page),
                leading = pagerState.settledPage == page,
                onShow = { pagerState.currentPage == page },
                wideLayout = wideLayout,
                scrim = scrim,
                horizontalPadding = horizontalPadding,
                platform = platform,
                onOpenDetails = { onOpenDetails(item) },
                onPlay = { onPlayPreviewTitle(item) },
                onMenuOpenChange = { menus.report(page, it) },
            )
        }

        if (count > 1) {
            HeroPageIndicator(
                count = count,
                pagerState = pagerState,
                showArrows = wideLayout,
                onSelect = goTo,
                modifier = Modifier.align(Alignment.BottomCenter).padding(pageSides()).padding(bottom = 14.dp),
            )
        }
    }
}

/**
 * Turns the hero one page for each sideways turn of a mouse wheel's notch or swipe of a touchpad, by [turn]ing one
 * page forward (1) or back (-1), as the arrows do. Compose would scroll the pager by the wheel's delta and snap it,
 * so a notch nudged it and sprang back, and a swipe ran on over several pages. A gesture is a touchpad's pan, from
 * its fingers touching to their lifting, or the wheel events that follow each other within [SCROLL_IDLE_MS], a
 * touchpad's momentum included; it turns a page once it has moved [WheelTurn] sideways, and no more. One that starts
 * while the pager is still moving turns none, so the notches of a spun wheel never pile up into a run of pages. Up
 * and down it leaves to the page around, which scrolls on over the hero.
 */
private fun Modifier.wheelTurns(pagerState: PagerState, rtl: Boolean, turn: (Int) -> Unit): Modifier =
    pointerInput(pagerState, rtl) {
        val gesture = WheelGesture(step = wheelStep.toPx(), threshold = WheelTurn.toPx())
        awaitPointerEventScope {
            while (true) {
                val pages = gesture.take(awaitPointerEvent(PointerEventPass.Initial), pagerState.isScrollInProgress)
                // Dragged left, the next page comes in: from the right, or from the left right to left.
                if (pages != 0) turn(if (rtl) -pages else pages)
            }
        }
    }

/** The sideways wheel or touchpad gesture running over the hero, if any; see [wheelTurns]. */
private class WheelGesture(private val step: Float, private val threshold: Float) {
    private var last = Long.MIN_VALUE / 2
    private var moved = Offset.Zero
    private var spent = false

    /** Whether a touchpad's fingers are down: its pan runs on through any pause, until they lift. */
    private var panning = false

    /** Whether the gesture runs sideways, so its events are the hero's alone. */
    private var taken = false

    /**
     * Takes [event] into the gesture, consuming it while the gesture runs sideways, and returns the pages to turn:
     * 1 once it has dragged the content [threshold] to the left, -1 to the right, otherwise 0. A gesture that
     * starts while the pager is [moving] turns none.
     */
    fun take(event: PointerEvent, moving: Boolean): Int {
        if (event.type == PointerEventType.PanEnd) return end(event)
        // As a finger would drag the content: a wheel turned right drags it left.
        val delta = event.takeIf { e -> e.changes.none { it.isConsumed } }?.scrolled(step) ?: return 0
        val time = event.changes.firstOrNull()?.uptimeMillis ?: 0L
        if (event.type == PointerEventType.PanStart || (!panning && time - last > SCROLL_IDLE_MS)) {
            moved = Offset.Zero
            spent = moving
            taken = false
        }
        panning = event.type != PointerEventType.Scroll
        last = time
        moved += delta
        if (abs(moved.x) <= abs(moved.y)) return 0
        taken = true
        event.changes.forEach { it.consume() }
        val turns = !spent && abs(moved.x) >= threshold
        if (turns) spent = true
        return when {
            !turns -> 0
            moved.x < 0f -> 1
            else -> -1
        }
    }

    /**
     * Ends a touchpad's pan as its fingers lift. A sideways one keeps the lifting from the pager too, which would
     * otherwise end a scroll of its own there and stop the page turning halfway.
     */
    private fun end(event: PointerEvent): Int {
        if (taken) event.changes.forEach { it.consume() }
        panning = false
        taken = false
        last = Long.MIN_VALUE / 2
        return 0
    }
}

@Composable
private fun PagerState.canPreview(page: Int): Boolean = settledPage == page && !isScrollInProgress && !tvPlayerOpen()

/** How far a wheel or touchpad must move the hero sideways to turn a page: a notch on any platform's wheel. */
private val WheelTurn = 3.dp

/**
 * Keeps a pager page fixed in the viewport: the pager still tracks the gesture, but the page cancels its own
 * slide so only the per-component swap animations move things.
 */
private fun Modifier.pinnedPage(offset: () -> Float): Modifier = graphicsLayer {
    // The pager places pages on whole pixels, so whole pixels cancel it exactly; a fraction left over would shift
    // the page against the hero's edges.
    translationX = -(offset() * size.width).roundToInt().toFloat()
}

/**
 * Swap motion for one hero component. [order] staggers components: later ones travel further and fade a bit
 * later, so logo, metadata, copy and actions peel away in sequence. Negative offsets leave to the left,
 * positive ones arrive from the right, exactly following the swipe direction.
 */
private fun Modifier.heroSwap(offset: () -> Float, order: Int): Modifier = graphicsLayer {
    val d = offset().coerceIn(-1f, 1f)
    val distance = abs(d)
    val delay = order * 0.06f
    alpha = 1f - ((distance - delay) / 0.42f).coerceIn(0f, 1f)
    translationX = d * SwapTravel.toPx() * (1f + order * 0.45f)
}

@Composable
private fun HeroPage(
    item: HeroItemDTO,
    watch: HeroWatch?,
    offset: () -> Float,
    active: Boolean,
    leading: Boolean,
    onShow: () -> Boolean,
    wideLayout: Boolean,
    scrim: HeroScrim,
    horizontalPadding: Dp,
    platform: QuayPlatformBridge,
    onOpenDetails: () -> Unit,
    onPlay: () -> Unit,
    onMenuOpenChange: (Boolean) -> Unit,
) {
    var streamUrl by remember(item.previewVideoId) { mutableStateOf<String?>(null) }
    var videoReady by remember(item.previewVideoId) { mutableStateOf(false) }

    LaunchedEffect(item.previewVideoId, active) {
        val videoId = item.previewVideoId
        if (!active || videoId == null) {
            videoReady = false
            return@LaunchedEffect
        }
        if (streamUrl == null) {
            delay(PREVIEW_SETTLE_DELAY_MS)
            streamUrl = runCatching {
                platform.withApi { it.videos.startPlayback(videoId).body().streamUrl }
            }.getOrNull()
        }
    }

    val showVideo = active && videoReady && streamUrl != null
    val videoAlpha by animateFloatAsState(
        targetValue = if (showVideo) 1f else 0f,
        animationSpec = tween(durationMillis = 500),
        label = "hero-preview-alpha",
    )
    val background = MaterialTheme.colorScheme.background

    val interactionSource = remember { MutableInteractionSource() }
    // The artwork runs under the rail to the window's edges; the copy and controls stay clear of it.
    val page = pagePadding()
    val direction = LocalLayoutDirection.current
    val pageStart = page.calculateStartPadding(direction)
    val pageEnd = page.calculateEndPadding(direction)
    // Pages are keyed by index, so a refreshed feed can put another title on this page: its menu starts closed.
    val menuState = remember(item.titleId, item.kind, item.tmdbId) { CardMenuState() }
    val menuOpen = menuState.anchor != null
    val reportMenuOpen by rememberUpdatedState(onMenuOpenChange)
    DisposableEffect(menuOpen) {
        reportMenuOpen(menuOpen)
        onDispose { if (menuOpen) reportMenuOpen(false) }
    }
    val menu = heroCardMenu(item)
    // On a TV the remote focuses the page's buttons (watch, More) rather than the whole page, which has no ring room.
    val tv = LocalTvMode.current
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().pinnedPage(offset)
            .focusProperties { canFocus = !tv }
            .clickableWithMenu(menuState, menu, interactionSource, onOpenDetails),
    ) {
        // Backdrop: the incoming page cross-fades over the outgoing one with a slight parallax drift.
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                val d = offset().coerceIn(-1f, 1f)
                alpha = if (d > 0f) 1f - d else 1f
                translationX = d * size.width * BACKDROP_DRIFT
                // Grow with the drift so the shifted backdrop never uncovers an edge mid-swipe.
                val cover = 1f + 2f * BACKDROP_DRIFT * abs(d)
                scaleX = cover
                scaleY = cover
            }.heroScrim(scrim, background, videoPlane = tv && showVideo),
        ) {
            HeroBackdrop(
                backdropPath = item.backdrop ?: item.poster,
                animateMotion = active && !videoReady,
                modifier = Modifier.fillMaxSize(),
            )
            streamUrl?.takeIf { active }?.let { url ->
                PreviewPlayerSurface(
                    streamUrl = url,
                    startPositionSeconds = item.previewStartSeconds,
                    muted = true,
                    active = active,
                    onFirstFrame = { videoReady = true },
                    modifier = Modifier.fillMaxSize().alpha(videoAlpha),
                )
            }
        }

        HeroCopy(
            item = item,
            watch = watch,
            offset = offset,
            wide = wideLayout,
            leading = leading,
            onShow = onShow,
            onOpenDetails = onOpenDetails,
            onPlay = onPlay,
            modifier = if (wideLayout) {
                Modifier.align(Alignment.BottomStart)
                    .padding(start = pageStart)
                    .widthIn(max = minOf(600.dp, (maxWidth - pageStart - pageEnd) * 0.58f))
                    .padding(start = horizontalPadding, end = 20.dp, top = 84.dp, bottom = 44.dp)
            } else {
                Modifier.align(Alignment.BottomCenter)
                    .padding(start = pageStart + 20.dp, end = pageEnd + 20.dp)
                    .padding(top = page.calculateTopPadding() + 84.dp, bottom = 40.dp)
            },
        )
        CardMenu(menuState, menu)
    }
}

/** The menu of a featured title: play it when it has a video, open it, and the watchlist and watched toggles. */
@Composable
private fun heroCardMenu(item: HeroItemDTO): CardMenuContent = CardMenuContent(
    header = CardMenuHeader(
        title = item.name,
        subtitle = item.year?.toString(),
        artworkUrl = tmdbArtworkUrl(item.backdrop, "w780") ?: tmdbArtworkUrl(item.poster, "w500"),
    ),
    actions = titleCardActions(
        ref = TitleRef.Hero(item),
        name = item.name,
        playable = item.titleId != null && item.previewVideoId != null,
        inProgress = false,
    ),
)

@Composable
private fun HeroCopy(
    item: HeroItemDTO,
    watch: HeroWatch?,
    offset: () -> Float,
    wide: Boolean,
    leading: Boolean,
    onShow: () -> Boolean,
    onOpenDetails: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasPreview = item.previewVideoId != null
    val copy = item.tagline?.takeIf { it.isNotBlank() } ?: item.overview
    val textAlign = if (wide) TextAlign.Start else TextAlign.Center
    // The page before stays pinned, unseen, in the same place: a TV remote's focus must not find its buttons there,
    // and moves on to the next page's halfway through a turn, when that is the one to see.
    val tv = LocalTvMode.current
    Column(
        modifier = modifier.fillMaxWidth().focusProperties { if (tv && !onShow()) canFocus = false },
        horizontalAlignment = if (wide) Alignment.Start else Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TitleLogo(
            name = item.name,
            logoPath = item.logo,
            large = wide,
            centered = !wide,
            modifier = Modifier.heroSwap(offset, order = 0),
        )
        TitleRatingsRow(
            rottenTomatoes = item.rottenTomatoes,
            ageRating = ageRatingText(item.minimumAge, item.ageRating),
            details = "",
            textColor = Color.White,
            secondaryColor = Color.White.copy(alpha = 0.82f),
            modifier = Modifier.heroSwap(offset, order = 1),
        )
        if (copy.isNotBlank()) {
            Text(
                text = copy,
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White.copy(alpha = 0.76f),
                maxLines = if (wide) 3 else 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = textAlign,
                modifier = Modifier.padding(top = 2.dp).heroSwap(offset, order = 2),
            )
        }
        val actions = Modifier.padding(top = 8.dp).heroSwap(offset, order = 3)
        // On a TV, Home opens on the main button of the page on show, not on whatever row loaded first.
        val first = Modifier.tvInitialFocus(enabled = leading)
        if (hasPreview) {
            val (label, detail) = heroWatchLines(watch)
            HeroWatchButtons(
                label = label,
                subtitle = detail,
                moreLabel = quayString(Res.string.hero_more),
                onPlay = onPlay,
                onMore = onOpenDetails,
                modifier = actions.widthIn(max = 400.dp).fillMaxWidth(),
                watchModifier = first,
            )
        } else {
            HeroTextButton(quayString(Res.string.hero_explore), onOpenDetails, actions.then(first), primary = true)
        }
    }
}

@Composable
private fun HeroBackdrop(backdropPath: String?, animateMotion: Boolean, modifier: Modifier = Modifier) {
    val scale by animateFloatAsState(
        targetValue = if (animateMotion) 1.05f else 1.0f,
        animationSpec = tween(durationMillis = 10_000, easing = LinearEasing),
        label = "hero-scale",
    )
    ArtworkImage(
        model = tmdbArtworkUrl(backdropPath, "w1280"),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
    )
}

/** Wrapped distance between dot [index] and the pager's continuous position, in pages (0 = fully selected). */
private fun dotDistance(index: Int, count: Int, pagerState: PagerState): Float {
    val position = pagerState.currentPage + pagerState.currentPageOffsetFraction
    val wrapped = position - floor(position / count) * count
    val raw = abs(wrapped - index)
    return minOf(raw, count - raw).coerceAtMost(1f)
}

private val DotSize = 6.dp
private val ActiveDotWidth = 22.dp

/**
 * Centered page dots whose widths follow the pager position continuously, so the active pill stretches from
 * one dot to the next in lockstep with the swipe. Widths and colors are resolved during layout and drawing.
 */
@Composable
private fun HeroPageIndicator(
    count: Int,
    pagerState: PagerState,
    showArrows: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val step: (Int) -> Unit = { delta -> onSelect(pagerState.currentPage + delta) }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showArrows) {
            HeroArrowButton(onClick = { step(-1) }) {
                Icon(
                    Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = quayString(Res.string.hero_previous),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            repeat(count) { index ->
                Box(
                    modifier = Modifier
                        .layout { measurable, _ ->
                            val selection = 1f - dotDistance(index, count, pagerState)
                            val width = lerp(DotSize, ActiveDotWidth, selection).roundToPx()
                            val height = DotSize.roundToPx()
                            val placeable = measurable.measure(
                                Constraints.fixed(width, height),
                            )
                            layout(width, height) { placeable.place(0, 0) }
                        }
                        .drawBehind {
                            val selection = 1f - dotDistance(index, count, pagerState)
                            drawRoundRect(
                                color = Color.White.copy(alpha = lerp(0.35f, 1f, selection)),
                                cornerRadius = CornerRadius(size.height / 2f),
                            )
                        }
                        .clickable {
                            val current = (pagerState.currentPage % count + count) % count
                            var delta = (index - current + count) % count
                            if (delta > count / 2) delta -= count
                            step(delta)
                        },
                )
            }
        }
        if (showArrows) {
            HeroArrowButton(onClick = { step(1) }) {
                Icon(
                    Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = quayString(Res.string.hero_next),
                )
            }
        }
    }
}

@Composable
private fun HeroArrowButton(onClick: () -> Unit, icon: @Composable () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(32.dp),
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.40f),
        contentColor = Color.White,
    ) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
}

/** Whether the hero turns its pages by itself: not while a TV remote's focus is on it, so its buttons stay put. */
private fun heroTurns(turning: Boolean, tv: Boolean, focusInside: Boolean): Boolean = turning && !(tv && focusInside)
