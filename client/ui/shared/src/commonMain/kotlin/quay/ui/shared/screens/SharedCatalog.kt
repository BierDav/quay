package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.tmdbArtworkUrl

/** The UI language used to resolve localized metadata (titles, overviews, genres). */
internal fun contentLanguage(): String = Locale.current.language.ifBlank { "en" }

/** Imports a TMDB catalog entry into the library and returns the new title id, or null on failure. */
internal suspend fun importCatalogItem(platform: QuayPlatformBridge, item: CatalogItemDTO): String? = runCatching {
    val kind = when (item.kind) {
        CatalogItemDTO.Kind.MOVIE -> ImportTMDBInputBody.Kind.MOVIE
        CatalogItemDTO.Kind.SHOW -> ImportTMDBInputBody.Kind.SHOW
    }
    platform.withApi { api ->
        api.catalog.importTMDBTitle(ImportTMDBInputBody(kind = kind, tmdbId = item.tmdbId)).body().titleId
    }
}.getOrNull()

@Composable
internal fun CatalogShelf(
    title: String,
    items: List<CatalogItemDTO>,
    posterWidth: Dp,
    horizontalPadding: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = horizontalPadding),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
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
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier.clip(shape).clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AsyncImage(
            model = tmdbArtworkUrl(item.poster, "w342") ?: tmdbArtworkUrl(item.backdrop, "w500"),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
        )
        Text(
            text = item.name,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
        item.year?.let { year ->
            Text(
                text = year.toString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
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
