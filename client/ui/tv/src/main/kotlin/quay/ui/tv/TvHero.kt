package quay.ui.tv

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Carousel
import androidx.tv.material3.CarouselDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.OutlinedButton
import androidx.tv.material3.Text
import androidx.tv.material3.rememberCarouselState
import quay.api.generated.models.HeroItemDTO
import quay.ui.shared.tmdbArtworkUrl

internal val TV_HERO_HEIGHT = 380.dp

/** Featured titles that page with D-pad left/right; Play and Details act on the visible one. */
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
    val state = rememberCarouselState()
    Carousel(
        itemCount = items.size,
        modifier = modifier
            .fillMaxWidth()
            .height(TV_HERO_HEIGHT)
            .onFocusChanged { if (it.hasFocus) onFocus() },
        carouselState = state,
        autoScrollDurationMillis = 9_000,
        carouselIndicator = {
            CarouselDefaults.IndicatorRow(
                itemCount = items.size,
                activeItemIndex = state.activeItemIndex,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = TvSafeHorizontal, bottom = 20.dp),
            )
        },
    ) { index ->
        TvHeroSlide(
            item = items[index],
            focus = focus,
            onPlay = { onPlay(items[index]) },
            onDetails = { onDetails(items[index]) },
        )
    }
}

@Composable
private fun TvHeroSlide(
    item: HeroItemDTO,
    focus: TvFocusMemory,
    onPlay: () -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        TvBackdrop(tmdbArtworkUrl(item.backdrop, "w1280"), Modifier.fillMaxSize())
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = TvSafeHorizontal, bottom = 24.dp)
                .widthIn(max = 440.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val playable = item.previewVideoId != null
                if (playable) {
                    Button(
                        onClick = onPlay,
                        modifier = Modifier.restorableFocus(focus, HOME_INITIAL_FOCUS),
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, Modifier.size(20.dp))
                        Text("Play", Modifier.padding(start = 8.dp))
                    }
                }
                OutlinedButton(
                    onClick = onDetails,
                    // Right from the last button pages the carousel instead of jumping up to the top bar.
                    modifier = Modifier
                        .restorableFocus(focus, if (playable) "hero-details" else HOME_INITIAL_FOCUS)
                        .focusProperties { right = FocusRequester.Cancel },
                    contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                ) {
                    Text("Details", Modifier.padding(end = 8.dp))
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, Modifier.size(20.dp))
                }
            }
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
