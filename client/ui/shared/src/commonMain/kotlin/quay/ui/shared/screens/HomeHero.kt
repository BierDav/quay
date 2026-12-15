package quay.ui.shared.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Info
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.HeroItemDTO
import quay.player.PreviewPlayerSurface
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.hero_details
import quay.ui.resources.hero_explore
import quay.ui.resources.hero_mute
import quay.ui.resources.hero_next
import quay.ui.resources.hero_previous
import quay.ui.resources.hero_unmute
import quay.ui.resources.title_watch_now
import quay.ui.shared.LocalPageSettled
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.pagePadding
import quay.ui.shared.pageSides
import quay.ui.shared.tmdbArtworkUrl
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

internal fun homeHeroHeight(wide: Boolean): Dp = if (wide) 520.dp else 540.dp

/**
 * Home hero with the title detail screen's layout: scrimmed artwork, title logo, metadata, copy and a Watch now
 * pill. Swiping does not slide whole slides; each page stays pinned and its parts (backdrop, logo, metadata,
 * copy, actions) swap individually, moving left or right in step with the gesture.
 */
@Composable
internal fun HomeHeroCarousel(
    items: List<HeroItemDTO>,
    heroVisible: Boolean,
    wideLayout: Boolean,
    horizontalPadding: Dp,
    platform: QuayPlatformBridge,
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
            horizontalPadding = horizontalPadding,
            platform = platform,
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
private fun HeroPager(
    items: List<HeroItemDTO>,
    pagerState: PagerState,
    heroVisible: Boolean,
    wideLayout: Boolean,
    horizontalPadding: Dp,
    platform: QuayPlatformBridge,
    onOpenDetails: (HeroItemDTO) -> Unit,
    onPlayPreviewTitle: (HeroItemDTO) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = items.size
    val scope = rememberCoroutineScope()
    var muted by remember { mutableStateOf(true) }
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

    // Gently cycle featured titles while idle and visible; pause when dragging or scrolled away.
    LaunchedEffect(pagerState.settledPage, pagerState.isScrollInProgress, turning, items) {
        if (!turning || count <= 1 || pagerState.isScrollInProgress) return@LaunchedEffect
        val current = items[pagerState.settledPage % count]
        delay(if (current.previewVideoId != null) PREVIEW_ADVANCE_MS else STATIC_ADVANCE_MS)
        // Launched outside this effect: the animation flips isScrollInProgress, which restarts the effect.
        goTo(pagerState.settledPage + 1)
    }

    Box(
        modifier = modifier.fillMaxWidth().height(homeHeroHeight(wideLayout)).clipToBounds().testTag(HOME_HERO_TAG),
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
                offset = offset,
                active = visible && pagerState.settledPage == page && !pagerState.isScrollInProgress,
                muted = muted,
                onToggleMute = { muted = !muted },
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
    offset: () -> Float,
    active: Boolean,
    muted: Boolean,
    onToggleMute: () -> Unit,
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
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().pinnedPage(offset)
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
            }.heroScrim(scrim, background),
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
                    muted = muted,
                    active = active,
                    onFirstFrame = { videoReady = true },
                    modifier = Modifier.fillMaxSize().alpha(videoAlpha),
                )
            }
        }

        HeroCopy(
            item = item,
            offset = offset,
            wide = wideLayout,
            onOpenDetails = onOpenDetails,
            onPlay = onPlay,
            modifier = if (wideLayout) {
                Modifier.align(Alignment.BottomStart)
                    .padding(start = pageStart)
                    .widthIn(max = minOf(600.dp, (maxWidth - pageStart - pageEnd) * 0.58f))
                    .padding(start = horizontalPadding, end = 20.dp, top = 84.dp, bottom = 52.dp)
            } else {
                Modifier.align(Alignment.BottomCenter)
                    .padding(start = pageStart + 20.dp, end = pageEnd + 20.dp)
                    .padding(top = page.calculateTopPadding() + 84.dp, bottom = 48.dp)
            },
        )

        if (showVideo) {
            HeroMuteButton(
                muted = muted,
                onToggle = onToggleMute,
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = pageEnd + horizontalPadding, bottom = 52.dp)
                    .heroSwap(offset, order = 3),
            )
        }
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
    offset: () -> Float,
    wide: Boolean,
    onOpenDetails: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasPreview = item.previewVideoId != null
    val copy = item.tagline?.takeIf { it.isNotBlank() } ?: item.overview
    val metadata = buildList {
        item.year?.let { add(it.toString()) }
        addAll(item.genres.take(3))
    }
    val textAlign = if (wide) TextAlign.Start else TextAlign.Center
    Column(
        modifier = modifier.fillMaxWidth(),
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
        if (metadata.isNotEmpty() || item.rottenTomatoes != null) {
            Row(
                modifier = Modifier.heroSwap(offset, order = 1),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (metadata.isNotEmpty()) {
                    Text(
                        text = metadata.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.82f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = textAlign,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                item.rottenTomatoes?.let { score -> RottenTomatoesBadge(score = score, textColor = Color.White) }
            }
        }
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
        Row(
            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(top = 8.dp).heroSwap(offset, order = 3),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WatchNowPill(
                label = quayString(if (hasPreview) Res.string.title_watch_now else Res.string.hero_explore),
                subtitle = "",
                onClick = if (hasPreview) onPlay else onOpenDetails,
                modifier = Modifier.weight(1f),
            )
            if (hasPreview) HeroPillButton(quayString(Res.string.hero_details), Icons.Rounded.Info, onOpenDetails)
        }
    }
}

@Composable
private fun HeroMuteButton(muted: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onToggle,
        modifier = modifier
            .size(40.dp)
            .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape),
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.55f),
        contentColor = Color.White,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (muted) {
                    Icons.AutoMirrored.Rounded.VolumeOff
                } else {
                    Icons.AutoMirrored.Rounded.VolumeUp
                },
                contentDescription = quayString(if (muted) Res.string.hero_unmute else Res.string.hero_mute),
                modifier = Modifier.size(20.dp),
            )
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
    AsyncImage(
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
