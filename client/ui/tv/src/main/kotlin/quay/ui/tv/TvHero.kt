package quay.ui.tv

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.tv.material3.CarouselDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import quay.api.generated.models.HeroItemDTO
import quay.player.PreviewPlayerSurface
import quay.ui.shared.screens.LocalLogoBackdrop
import quay.ui.shared.screens.TitleLogoImage
import quay.ui.shared.screens.rememberLogoBackdrop
import quay.ui.shared.tmdbArtworkUrl

internal val TV_HERO_HEIGHT = 380.dp

/** How long a slide shows before the hero moves on by itself, while focus is elsewhere. */
private const val HERO_ADVANCE_MS = 9_000L

/** How long a slide with a preview shows: long enough for the preview's clip to play. */
private const val PREVIEW_ADVANCE_MS = 28_000L

/** How long a slide rests before its preview loads, so paging through slides doesn't start every one. */
private const val PREVIEW_SETTLE_DELAY_MS = 1_200L

/**
 * Featured titles that page with D-pad left and right; Explore opens the visible one. Explore is the hero's only
 * button, so left and right always turn the slides, wrapping at either end. A slide with a preview plays it, with its
 * sound, while the app is in front and the hero shows on screen; the slides move on by themselves only while it shows.
 * Only the remote moves focus into it. Compose for TV's Carousel takes focus itself
 * while any accessibility service runs, each time it comes back on screen or moves on, which jumped Home to the top.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvHeroCarousel(
    items: List<HeroItemDTO>,
    focus: TvFocusMemory,
    visible: Boolean,
    onExplore: (HeroItemDTO) -> Unit,
    previewStream: suspend (videoId: String) -> String?,
    onFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    var focused by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    val active = index.coerceIn(0, items.lastIndex)
    val item = items[active]
    val logoBackdrop = rememberLogoBackdrop(item.backdrop)
    LaunchedEffect(focused, visible, active, items.size) {
        if (focused || !visible || items.size < 2) return@LaunchedEffect
        delay(if (item.previewVideoId != null) PREVIEW_ADVANCE_MS else HERO_ADVANCE_MS)
        index = (active + 1) % items.size
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(TV_HERO_HEIGHT)
            // The preview's center-cropped video would otherwise draw past the hero into the shelves below.
            .clipToBounds()
            .onFocusChanged {
                focused = it.hasFocus
                if (it.hasFocus) onFocus()
            }
            .heroPaging(pages = items.size > 1) { by -> index = (active + by).mod(items.size) },
    ) {
        Crossfade(item, Modifier.fillMaxSize(), label = "hero-backdrop") { shown ->
            val backdrop = if (shown == item) logoBackdrop else rememberLogoBackdrop(shown.backdrop)
            TvBackdrop(tmdbArtworkUrl(shown.backdrop, "w1280"), backdrop, Modifier.fillMaxSize()) {
                TvHeroPreview(
                    shown,
                    active = resumed && visible && shown == item,
                    previewStream,
                    Modifier.fillMaxSize(),
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = TvSafeHorizontal, bottom = 24.dp)
                .widthIn(max = 440.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Crossfade(item, label = "hero-text") { shown ->
                CompositionLocalProvider(LocalLogoBackdrop provides logoBackdrop.takeIf { shown == item }) {
                    TvHeroText(shown)
                }
            }
            // Stays in place while the slides change, so focus stays on it.
            TvButton(
                onClick = { onExplore(item) },
                modifier = Modifier.restorableFocus(focus, HOME_INITIAL_FOCUS),
                contentPadding = TvButtonWithIconPadding,
            ) {
                Text("Explore", Modifier.padding(end = 8.dp))
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, Modifier.size(20.dp))
            }
        }
        CarouselDefaults.IndicatorRow(
            itemCount = items.size,
            activeItemIndex = active,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = TvSafeHorizontal, bottom = 20.dp),
        )
    }
}

/** Left and right on the hero turn its slides, [page] by one either way, when it has more than one. */
private fun Modifier.heroPaging(pages: Boolean, page: (Int) -> Unit): Modifier = onKeyEvent { event ->
    if (!pages || event.type != KeyEventType.KeyDown) return@onKeyEvent false
    when (event.key) {
        Key.DirectionRight -> true.also { page(1) }
        Key.DirectionLeft -> true.also { page(-1) }
        else -> false
    }
}

/**
 * [item]'s preview over its backdrop, with sound, fading in once it shows its first frame. It plays only while
 * [active]: the visible slide, on screen, with the app in front.
 */
@Composable
private fun TvHeroPreview(
    item: HeroItemDTO,
    active: Boolean,
    previewStream: suspend (videoId: String) -> String?,
    modifier: Modifier = Modifier,
) {
    val videoId = item.previewVideoId ?: return
    val streamOf by rememberUpdatedState(previewStream)
    var streamUrl by remember(videoId) { mutableStateOf<String?>(null) }
    var ready by remember(videoId) { mutableStateOf(false) }
    // Mounted only once the hero stayed active for a moment, so scrolling back and forth across the
    // visibility threshold does not create a player and restart the clip on every crossing.
    var mounted by remember(videoId) { mutableStateOf(false) }
    LaunchedEffect(videoId, active) {
        if (!active) {
            ready = false
            mounted = false
            return@LaunchedEffect
        }
        delay(PREVIEW_SETTLE_DELAY_MS)
        if (streamUrl == null) streamUrl = streamOf(videoId)
        mounted = true
    }
    val alpha by animateFloatAsState(if (active && ready) 1f else 0f, tween(500), label = "hero-preview-alpha")
    val url = streamUrl
    if (active && mounted && url != null) {
        PreviewPlayerSurface(
            streamUrl = url,
            startPositionSeconds = item.previewStartSeconds,
            // A TV is watched from across the room: its preview plays with sound, unlike on the other platforms.
            muted = false,
            active = true,
            onFirstFrame = { ready = true },
            modifier = modifier.graphicsLayer { this.alpha = alpha },
        )
    }
}

@Composable
private fun TvHeroText(item: HeroItemDTO, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TvTitleLogo(logoPath = item.logo, name = item.name)
        val metadata = listOfNotNull(item.year?.toString()) + item.genres.take(3)
        if (metadata.isNotEmpty()) {
            Text(
                metadata.joinToString(" · "),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (item.overview.isNotBlank()) {
            Text(
                item.overview,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The title's logo artwork, or its name in large type when there is no logo. */
@Composable
internal fun TvTitleLogo(logoPath: String?, name: String, modifier: Modifier = Modifier) {
    val logo = tmdbArtworkUrl(logoPath, "w500")
    if (logo != null) {
        TitleLogoImage(
            url = logo,
            contentDescription = name,
            alignment = Alignment.CenterStart,
            modifier = modifier.heightIn(max = 96.dp).widthIn(max = 360.dp).fillMaxWidth().height(96.dp),
        )
    } else {
        Text(
            name,
            style = MaterialTheme.typography.displaySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}
