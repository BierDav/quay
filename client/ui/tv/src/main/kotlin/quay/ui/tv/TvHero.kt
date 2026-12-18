package quay.ui.tv

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.CarouselDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import quay.api.generated.models.HeroItemDTO
import quay.ui.shared.tmdbArtworkUrl

internal val TV_HERO_HEIGHT = 380.dp

/** How long a slide shows before the hero moves on by itself, while focus is elsewhere. */
private const val HERO_ADVANCE_MS = 9_000L

/**
 * Featured titles that page with D-pad left and right past the buttons; Play and Details act on the visible one.
 * Only the remote moves focus into it. Compose for TV's Carousel takes focus itself while any accessibility
 * service runs, each time it comes back on screen or moves on, which jumped Home to the top.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvHeroCarousel(
    items: List<HeroItemDTO>,
    focus: TvFocusMemory,
    onPlay: (HeroItemDTO) -> Unit,
    onDetails: (HeroItemDTO) -> Unit,
    onFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    var focused by remember { mutableStateOf(false) }
    val active = index.coerceIn(0, items.lastIndex)
    val item = items[active]
    val details = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(focused, active, items.size) {
        if (focused || items.size < 2) return@LaunchedEffect
        delay(HERO_ADVANCE_MS)
        index = (active + 1) % items.size
    }
    fun page(by: Int): Boolean {
        if (items.size < 2) return false
        val next = (active + by).mod(items.size)
        // Play only shows on slides that can play: don't let focus fall off with it.
        if (items[next].previewVideoId == null) details.requestFocus()
        index = next
        return true
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(TV_HERO_HEIGHT)
            .onFocusChanged {
                focused = it.hasFocus
                if (it.hasFocus) onFocus()
            }
            .heroPaging(canPageBack = active > 0, pages = items.size > 1, focusManager, ::page),
    ) {
        Crossfade(item, Modifier.fillMaxSize(), label = "hero-backdrop") {
            TvBackdrop(tmdbArtworkUrl(it.backdrop, "w1280"), Modifier.fillMaxSize())
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = TvSafeHorizontal, bottom = 24.dp)
                .widthIn(max = 440.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Crossfade(item, label = "hero-text") { TvHeroText(it) }
            TvHeroButtons(
                playable = item.previewVideoId != null,
                focus = focus,
                details = details,
                onPlay = { onPlay(item) },
                onDetails = { onDetails(item) },
            )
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

/**
 * Right past the hero's buttons pages on, and so does left past them except on the first slide, where it opens the
 * sidebar: [page] by one slide either way.
 */
private fun Modifier.heroPaging(
    canPageBack: Boolean,
    pages: Boolean,
    focusManager: FocusManager,
    page: (Int) -> Boolean,
): Modifier = onKeyEvent { event ->
    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
    when (event.key) {
        Key.DirectionRight -> focusManager.moveFocus(FocusDirection.Right) || page(1)
        Key.DirectionLeft -> focusManager.moveFocus(FocusDirection.Left) || page(-1)
        else -> false
    }
}.focusProperties {
    onExit = {
        val paging = requestedFocusDirection == FocusDirection.Right ||
            (requestedFocusDirection == FocusDirection.Left && canPageBack)
        if (paging && pages) cancelFocusChange()
    }
}.focusGroup()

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

/** Play and Details stay in place while the slides change, so focus stays on them. */
@Composable
private fun TvHeroButtons(
    playable: Boolean,
    focus: TvFocusMemory,
    details: FocusRequester,
    onPlay: () -> Unit,
    onDetails: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (playable) {
            TvButton(
                onClick = onPlay,
                modifier = Modifier.restorableFocus(focus, HOME_INITIAL_FOCUS),
                contentPadding = TvButtonWithIconPadding,
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, Modifier.size(20.dp))
                Text("Play", Modifier.padding(start = 8.dp))
            }
        }
        TvButton(
            onClick = onDetails,
            outlined = true,
            modifier = Modifier
                .focusRequester(details)
                // Its own key whatever the slide, so Back from a page it opened finds it after paging.
                .restorableFocus(focus, "hero-details")
                .then(if (playable) Modifier else Modifier.restorableFocus(focus, HOME_INITIAL_FOCUS, track = false)),
            contentPadding = TvButtonWithIconPadding,
        ) {
            Text("Details", Modifier.padding(end = 8.dp))
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, Modifier.size(20.dp))
        }
    }
}

/** The title's logo artwork, or its name in large type when there is no logo. */
@Composable
internal fun TvTitleLogo(logoPath: String?, name: String, modifier: Modifier = Modifier) {
    val logo = tmdbArtworkUrl(logoPath, "w500")
    if (logo != null) {
        TvImage(
            url = logo,
            contentScale = ContentScale.Fit,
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
