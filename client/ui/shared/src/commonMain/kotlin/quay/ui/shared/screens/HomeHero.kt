package quay.ui.shared.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.HeroItemDTO
import quay.player.PreviewPlayerSurface
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.tmdbArtworkUrl

private const val PREVIEW_SETTLE_DELAY_MS = 1_200L
private const val STATIC_ADVANCE_MS = 9_000L
private const val PREVIEW_ADVANCE_MS = 28_000L

/**
 * Full-bleed home hero carousel with Netflix-style in-place muted previews for playable library titles,
 * TMDB title logos, Rotten Tomatoes critic scores, and direct Watch/Details actions.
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
    val pagerState = rememberPagerState(pageCount = { items.size })
    val scope = rememberCoroutineScope()
    var muted by remember { mutableStateOf(true) }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    val visible = heroVisible && resumed
    val heroHeight = if (wideLayout) 500.dp else 440.dp

    // Gently cycle featured titles while idle and visible; pause when dragging or scrolled away.
    LaunchedEffect(pagerState.currentPage, pagerState.isScrollInProgress, visible, items) {
        if (!visible || items.size <= 1 || pagerState.isScrollInProgress) return@LaunchedEffect
        val current = items.getOrNull(pagerState.currentPage) ?: return@LaunchedEffect
        delay(if (current.previewVideoId != null) PREVIEW_ADVANCE_MS else STATIC_ADVANCE_MS)
        // The animation itself flips isScrollInProgress and restarts the timer.
        scope.launch { pagerState.animateScrollToPage((pagerState.currentPage + 1) % items.size) }
    }

    val railArtwork = items.getOrNull(pagerState.settledPage)?.let { tmdbArtworkUrl(it.backdrop ?: it.poster, "w1280") }
    Box(
        modifier = modifier.fillMaxWidth().height(heroHeight).clipToBounds()
            .railArtwork(railArtwork) { pagerState.getOffsetDistanceInPages(pagerState.settledPage) },
    ) {
        HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
            val item = items[page]
            val active = visible && pagerState.currentPage == page && !pagerState.isScrollInProgress
            HeroSlide(
                item = item,
                active = active,
                muted = muted,
                onToggleMute = { muted = !muted },
                wideLayout = wideLayout,
                horizontalPadding = horizontalPadding,
                platform = platform,
                onOpenDetails = { onOpenDetails(item) },
                onPlay = { onPlayPreviewTitle(item) },
            )
        }

        if (items.size > 1) {
            HeroCarouselControls(items.size, pagerState.currentPage, wideLayout, horizontalPadding) { page ->
                scope.launch { pagerState.animateScrollToPage(page) }
            }
        }
    }
}

@Composable
private fun BoxScope.HeroCarouselControls(
    count: Int,
    current: Int,
    wideLayout: Boolean,
    horizontalPadding: Dp,
    onSelect: (Int) -> Unit,
) {
    if (wideLayout) {
        HeroArrowButton(
            onClick = { onSelect((current - 1 + count) % count) },
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 12.dp),
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Previous featured title")
        }
        HeroArrowButton(
            onClick = { onSelect((current + 1) % count) },
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 12.dp),
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "Next featured title")
        }
    }
    HeroPageDots(
        count = count,
        current = current,
        onSelect = onSelect,
        modifier = if (wideLayout) {
            Modifier.align(Alignment.BottomStart).padding(start = horizontalPadding, bottom = 8.dp)
        } else {
            Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
        },
    )
}

@Composable
private fun HeroSlide(
    item: HeroItemDTO,
    active: Boolean,
    muted: Boolean,
    onToggleMute: () -> Unit,
    wideLayout: Boolean,
    horizontalPadding: Dp,
    platform: QuayPlatformBridge,
    onOpenDetails: () -> Unit,
    onPlay: () -> Unit,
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

    val videoAlpha by animateFloatAsState(
        targetValue = if (active && videoReady && streamUrl != null) 1f else 0f,
        animationSpec = tween(durationMillis = 500),
        label = "hero-preview-alpha",
    )

    Box(modifier = Modifier.fillMaxSize().clickable(onClick = onOpenDetails)) {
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
        HeroScrim(wideLayout)
        HeroContentOverlay(
            item = item,
            wideLayout = wideLayout,
            horizontalPadding = horizontalPadding,
            onOpenDetails = onOpenDetails,
            onPlay = onPlay,
            modifier = Modifier.align(Alignment.BottomStart),
        )
        if (item.previewVideoId != null && videoReady && active) {
            HeroMuteButton(
                muted = muted,
                onToggle = onToggleMute,
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = horizontalPadding, bottom = 36.dp),
            )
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
                contentDescription = if (muted) "Unmute preview" else "Mute preview",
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

@Composable
private fun HeroScrim(wideLayout: Boolean, modifier: Modifier = Modifier) {
    val bg = MaterialTheme.colorScheme.background
    Box(modifier = modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.42f),
                    0.24f to Color.Transparent,
                    0.50f to bg.copy(alpha = 0.22f),
                    0.80f to bg.copy(alpha = 0.86f),
                    1f to bg,
                ),
            ),
        )
        if (wideLayout) {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        0f to bg.copy(alpha = 0.82f),
                        0.45f to bg.copy(alpha = 0.30f),
                        0.75f to Color.Transparent,
                        1f to Color.Transparent,
                    ),
                ),
            )
        }
    }
}

@Composable
private fun HeroContentOverlay(
    item: HeroItemDTO,
    wideLayout: Boolean,
    horizontalPadding: Dp,
    onOpenDetails: () -> Unit,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasPreview = item.previewVideoId != null
    val copy = item.tagline?.takeIf { it.isNotBlank() } ?: item.overview
    val metaParts = buildList {
        item.year?.let { add(it.toString()) }
        addAll(item.genres.take(3))
    }

    Column(
        modifier = modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = horizontalPadding, end = horizontalPadding + if (hasPreview) 52.dp else 0.dp)
            .padding(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HeroTitleTreatment(name = item.name, logoPath = item.logo, wideLayout = wideLayout)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (metaParts.isNotEmpty()) {
                Text(
                    text = metaParts.joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            item.rottenTomatoes?.let { score ->
                RottenTomatoesBadge(
                    score = score,
                    textColor = Color.White,
                )
            }
        }
        if (copy.isNotBlank()) {
            Text(
                text = copy,
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.78f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                onClick = if (hasPreview) onPlay else onOpenDetails,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                    Text(
                        text = if (hasPreview) "Watch now" else "Explore",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }
            if (hasPreview) {
                Surface(
                    onClick = onOpenDetails,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text("Details", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroTitleTreatment(name: String, logoPath: String?, wideLayout: Boolean) {
    val logoUrl = tmdbArtworkUrl(logoPath, "w500")
    var logoFailed by remember(logoUrl) { mutableStateOf(false) }
    if (logoUrl != null && !logoFailed) {
        AsyncImage(
            model = logoUrl,
            contentDescription = name,
            contentScale = ContentScale.Fit,
            alignment = Alignment.BottomStart,
            onError = { logoFailed = true },
            modifier = Modifier.widthIn(max = if (wideLayout) 320.dp else 240.dp)
                .heightIn(max = if (wideLayout) 82.dp else 64.dp),
        )
    } else {
        Text(
            text = name,
            style = (if (wideLayout) MaterialTheme.typography.displaySmall else MaterialTheme.typography.headlineMedium)
                .copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.6).sp),
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HeroArrowButton(onClick: () -> Unit, modifier: Modifier = Modifier, icon: @Composable () -> Unit) {
    Surface(
        modifier = modifier.size(40.dp),
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.45f),
        contentColor = Color.White,
    ) {
        IconButton(onClick = onClick, content = icon)
    }
}

@Composable
private fun HeroPageDots(count: Int, current: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { index ->
            val selected = index == current
            val width by animateDpAsState(if (selected) 20.dp else 6.dp, label = "hero-dot-width")
            Box(
                modifier = Modifier
                    .height(6.dp)
                    .width(width)
                    .clip(CircleShape)
                    .background(if (selected) Color.White else Color.White.copy(alpha = 0.35f))
                    .clickable { onSelect(index) },
            )
        }
    }
}
