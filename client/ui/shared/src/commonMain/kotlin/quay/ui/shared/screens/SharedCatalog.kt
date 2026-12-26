package quay.ui.shared.screens

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HeroItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.LocalQuayLanguage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.catalog_see_all
import quay.ui.shared.ArtworkImage
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.gutters
import quay.ui.shared.tmdbArtworkUrl
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.tvRememberFocus
import quay.ui.shared.tv.tvRingShape

internal const val LOCAL_LIBRARY_SOURCE = "local:library"
internal const val LOCAL_WATCHLIST_SOURCE = "local:watchlist"

/** Titles the profile disliked, which Home hides. */
data class DislikedTitles(val libraryIds: Set<String>, val catalogIds: Set<Pair<String, Int>>)

/** Observes the profile's disliked titles. */
@Composable
fun dislikedTitles(store: ProfileSyncStore): DislikedTitles {
    val disliked by remember(store) {
        store.session.database.watch { preferences().disliked(store.profileId) }
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    return remember(disliked) {
        DislikedTitles(
            libraryIds = disliked.map { it.id.value }.toSet(),
            catalogIds = disliked.map { it.kind.wireValue to it.tmdbId }.toSet(),
        )
    }
}

/** The [quay.data.model.LocalizedText] key for titles, overviews and genres: the device's chosen language. */
@Composable
fun contentLanguage(): String = LocalQuayLanguage.current.contentLanguage

/** The `language` the API forwards to TMDB for the device's chosen language (`de-DE` or `en-US`). */
@Composable
fun tmdbLanguageTag(): String = LocalQuayLanguage.current.tmdbLanguage

/** Imports a TMDB catalog entry into the library and returns the new title id, or null on failure. */
suspend fun importCatalogItem(platform: QuayPlatformBridge, item: CatalogItemDTO): String? = runCatching {
    val kind = when (item.kind) {
        CatalogItemDTO.Kind.MOVIE -> ImportTMDBInputBody.Kind.MOVIE
        CatalogItemDTO.Kind.SHOW -> ImportTMDBInputBody.Kind.SHOW
    }
    platform.withApi { api ->
        api.catalog.importTMDBTitle(ImportTMDBInputBody(kind = kind, tmdbId = item.tmdbId)).body().titleId
    }
}.getOrNull()

/** Opens or imports a hero item and returns its Quay title id, or null on failure. */
suspend fun resolveHeroTitleId(platform: QuayPlatformBridge, item: HeroItemDTO): String? {
    item.titleId?.let { return it }
    return runCatching {
        val kind = when (item.kind) {
            HeroItemDTO.Kind.MOVIE -> ImportTMDBInputBody.Kind.MOVIE
            HeroItemDTO.Kind.SHOW -> ImportTMDBInputBody.Kind.SHOW
        }
        platform.withApi { api ->
            api.catalog.importTMDBTitle(ImportTMDBInputBody(kind = kind, tmdbId = item.tmdbId)).body().titleId
        }
    }.getOrNull()
}

/**
 * Category header row with an optional arrow button to open the full paginated list for that category.
 */
@Composable
internal fun CategoryRowHeader(
    title: String,
    horizontalPadding: Dp,
    modifier: Modifier = Modifier,
    onSeeAll: (() -> Unit)? = null,
) {
    val tv = LocalTvMode.current
    val seeAll = if (onSeeAll != null) {
        // On a TV the ring is enough: the highlight would end right at the letters.
        val indication = LocalIndication.current.takeUnless { tv }
        // Beside the name is nothing to go to, and the remote would end up on a card of the row above or below.
        Modifier.tvRememberFocus().tvRingShape(Dp.Infinity, padding = 0.dp, horizontalPadding = 10.dp)
            .focusProperties { if (tv) end = FocusRequester.Cancel }
            .clickable(interactionSource = null, indication = indication, onClick = onSeeAll)
    } else {
        Modifier
    }
    // The whole row takes a click, but a TV remote's focus is only on what there is to see. The middle of the whole
    // row is the middle of the screen: Down from the first cards would pass it by, and from it lead to a card far off.
    // It starts where the cards do, so that Left from the first one leads to the rail and not up here.
    val row = modifier.fillMaxWidth()
    val sides = Modifier.padding(gutters(horizontalPadding))
    Row(
        modifier = if (tv) {
            row.then(sides).wrapContentWidth(Alignment.Start).then(seeAll).padding(vertical = 2.dp)
        } else {
            row.then(seeAll).then(sides).padding(vertical = 2.dp)
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (onSeeAll != null) {
            Box(
                modifier = Modifier.size(28.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = quayString(Res.string.catalog_see_all, title),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
internal fun CatalogShelf(
    title: String,
    items: List<CatalogItemDTO>,
    posterWidth: Dp,
    horizontalPadding: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
    modifier: Modifier = Modifier,
    onSeeAll: (() -> Unit)? = null,
    remembersCard: Boolean = false,
) {
    if (items.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CategoryRowHeader(title = title, horizontalPadding = horizontalPadding, onSeeAll = onSeeAll)
        ShelfRow(
            contentPadding = gutters(horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            remembersCard = remembersCard,
        ) {
            items(items, key = { "${it.kind}-${it.tmdbId}" }) { item ->
                CatalogPosterCard(
                    item = item,
                    modifier = Modifier.width(posterWidth),
                    onClick = { onSelect(item) },
                )
            }
        }
    }
}

@Composable
internal fun CatalogPosterCard(item: CatalogItemDTO, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = rememberCardMotion()
    MediaCard(motion, onClick, catalogCardMenu(item, poster = true), modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CardArtwork(motion, cornerRadius = 20.dp, modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f)) {
                ArtworkImage(
                    model = tmdbArtworkUrl(item.poster, "w342") ?: tmdbArtworkUrl(item.backdrop, "w500"),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().cardArtworkZoom(motion),
                )
            }
            CardText(
                text = item.name,
                motion = motion,
                style = MaterialTheme.typography.titleSmall,
                restColor = MaterialTheme.colorScheme.onSurface,
                liftColor = Color.White,
                maxLines = 2,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
            item.year?.let { year ->
                CardText(
                    text = year.toString(),
                    motion = motion,
                    style = MaterialTheme.typography.bodySmall,
                    restColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    liftColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }
    }
}

/** Number of grid columns for poster/thumbnail grids at a given content width. */
internal fun adaptiveColumns(maxWidth: Dp, compact: Int): Int = when {
    maxWidth >= 1100.dp -> compact + 3
    maxWidth >= 840.dp -> compact + 2
    maxWidth >= 600.dp -> compact + 1
    else -> compact
}

internal fun adaptiveHorizontalPadding(maxWidth: Dp): Dp = if (maxWidth >= 840.dp) 28.dp else 20.dp
