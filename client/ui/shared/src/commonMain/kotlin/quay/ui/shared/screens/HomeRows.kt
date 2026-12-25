package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HomeRowDTO
import quay.data.model.TitleSummary
import quay.ui.shared.ArtworkImage
import quay.ui.shared.TitleArtwork
import quay.ui.shared.gutters
import quay.ui.shared.home.at
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tmdbArtworkUrl

/**
 * Renders one personalized home feed row using its Netflix-inspired visual style: tall posters, widescreen
 * landscape backdrops, oversized Top 10 ranked numerals, or editorial spotlight cards.
 */
@Composable
internal fun HomeFeedRow(
    row: HomeRowDTO,
    posterWidth: Dp,
    cardWidth: Dp,
    horizontalPadding: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (row.items.isEmpty()) return
    when (row.style) {
        HomeRowDTO.Style.POSTER -> CatalogShelf(
            title = row.title,
            items = row.items,
            posterWidth = posterWidth,
            horizontalPadding = horizontalPadding,
            onSelect = onSelect,
            onSeeAll = onSeeAll,
            modifier = modifier,
        )

        HomeRowDTO.Style.LANDSCAPE -> LandscapeCatalogShelf(
            title = row.title,
            items = row.items,
            cardWidth = cardWidth,
            horizontalPadding = horizontalPadding,
            onSelect = onSelect,
            onSeeAll = onSeeAll,
            modifier = modifier,
        )

        HomeRowDTO.Style.TOP10 -> Top10CatalogShelf(
            title = row.title,
            items = row.items.take(10),
            posterWidth = posterWidth,
            horizontalPadding = horizontalPadding,
            onSelect = onSelect,
            onSeeAll = onSeeAll,
            modifier = modifier,
        )

        HomeRowDTO.Style.SPOTLIGHT -> SpotlightCatalogShelf(
            title = row.title,
            items = row.items,
            cardWidth = cardWidth + 56.dp,
            horizontalPadding = horizontalPadding,
            onSelect = onSelect,
            onSeeAll = onSeeAll,
            modifier = modifier,
        )
    }
}

@Composable
private fun LandscapeCatalogShelf(
    title: String,
    items: List<CatalogItemDTO>,
    cardWidth: Dp,
    horizontalPadding: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CategoryRowHeader(title = title, horizontalPadding = horizontalPadding, onSeeAll = onSeeAll)
        ShelfRow(
            contentPadding = gutters(horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items, key = { "${it.kind}-${it.tmdbId}" }) { item ->
                LandscapeCatalogCard(
                    item = item,
                    onClick = { onSelect(item) },
                    modifier = Modifier.width(cardWidth),
                )
            }
        }
    }
}

@Composable
private fun LandscapeCatalogCard(item: CatalogItemDTO, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = rememberCardMotion()
    MediaCard(motion, onClick, catalogCardMenu(item, poster = false), modifier) {
        CardArtwork(motion = motion, cornerRadius = 18.dp, modifier = Modifier.aspectRatio(16f / 9f)) {
            ArtworkImage(
                model = tmdbArtworkUrl(item.backdrop, "w780") ?: tmdbArtworkUrl(item.poster, "w500"),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().cardArtworkZoom(motion),
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.48f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.86f),
                    ),
                ),
            )
            Column(
                modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                item.year?.let { year ->
                    CardText(
                        text = year.toString(),
                        motion = motion,
                        style = MaterialTheme.typography.bodySmall,
                        restColor = Color.White.copy(alpha = 0.72f),
                        liftColor = Color.White.copy(alpha = 0.92f),
                    )
                }
            }
        }
    }
}

@Composable
private fun Top10CatalogShelf(
    title: String,
    items: List<CatalogItemDTO>,
    posterWidth: Dp,
    horizontalPadding: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CategoryRowHeader(title = title, horizontalPadding = horizontalPadding, onSeeAll = onSeeAll)
        ShelfRow(
            contentPadding = gutters(horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(items, key = { _, item -> "${item.kind}-${item.tmdbId}" }) { index, item ->
                Top10Card(
                    rank = index + 1,
                    item = item,
                    posterWidth = posterWidth,
                    onClick = { onSelect(item) },
                )
            }
        }
    }
}

@Composable
private fun Top10Card(rank: Int, item: CatalogItemDTO, posterWidth: Dp, onClick: () -> Unit) {
    val motion = rememberCardMotion()
    val posterHeight = posterWidth * 1.5f
    val numeralSpace = if (rank >= 10) 56.dp else 38.dp
    MediaCard(motion, onClick, catalogCardMenu(item, poster = true), Modifier.width(posterWidth + numeralSpace)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(modifier = Modifier.fillMaxWidth().height(posterHeight)) {
                Top10Numeral(
                    rank = rank,
                    modifier = Modifier.align(Alignment.BottomStart).offset(x = 2.dp, y = 12.dp),
                )
                CardArtwork(
                    motion = motion,
                    cornerRadius = 18.dp,
                    modifier = Modifier.align(Alignment.TopEnd).width(posterWidth).height(posterHeight),
                ) {
                    ArtworkImage(
                        model = tmdbArtworkUrl(item.poster, "w342") ?: tmdbArtworkUrl(item.backdrop, "w500"),
                        contentDescription = item.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().cardArtworkZoom(motion),
                    )
                }
            }
            CardText(
                text = item.name,
                motion = motion,
                style = MaterialTheme.typography.titleSmall,
                restColor = MaterialTheme.colorScheme.onSurface,
                liftColor = Color.White,
                modifier = Modifier.padding(start = numeralSpace + 2.dp),
            )
        }
    }
}

@Composable
private fun Top10Numeral(rank: Int, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.displayLarge.copy(
        fontSize = 86.sp,
        lineHeight = 86.sp,
        fontWeight = FontWeight.Black,
        letterSpacing = (-4).sp,
    )
    Box(modifier = modifier) {
        // Outlined stroke behind dark fill reproduces the crisp Netflix Top 10 badge.
        Text(
            text = rank.toString(),
            style = style.copy(drawStyle = Stroke(width = 5f, join = StrokeJoin.Round)),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            softWrap = false,
        )
        Text(
            text = rank.toString(),
            style = style,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            softWrap = false,
        )
    }
}

@Composable
private fun SpotlightCatalogShelf(
    title: String,
    items: List<CatalogItemDTO>,
    cardWidth: Dp,
    horizontalPadding: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CategoryRowHeader(title = title, horizontalPadding = horizontalPadding, onSeeAll = onSeeAll)
        ShelfRow(
            contentPadding = gutters(horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(items, key = { "${it.kind}-${it.tmdbId}" }) { item ->
                SpotlightCard(
                    item = item,
                    onClick = { onSelect(item) },
                    modifier = Modifier.width(cardWidth),
                )
            }
        }
    }
}

@Composable
private fun SpotlightCard(item: CatalogItemDTO, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val motion = rememberCardMotion()
    // The spotlight card is one surface, artwork and text together, so the whole of it lifts.
    MediaCard(motion, onClick, catalogCardMenu(item, poster = false), modifier) {
        CardArtwork(motion = motion, cornerRadius = 22.dp, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                ArtworkImage(
                    model = tmdbArtworkUrl(item.backdrop, "w780") ?: tmdbArtworkUrl(item.poster, "w500"),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clipToBounds()
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .cardArtworkZoom(motion),
                )
                SpotlightCaption(item, motion)
            }
        }
    }
}

@Composable
private fun SpotlightCaption(item: CatalogItemDTO, motion: CardMotion) {
    Column(
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CardText(
                text = item.name,
                motion = motion,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                restColor = MaterialTheme.colorScheme.onSurface,
                liftColor = Color.White,
                modifier = Modifier.weight(1f),
            )
            item.year?.let { year ->
                Text(
                    text = year.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        if (item.overview.isNotBlank()) {
            Text(
                text = item.overview,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Horizontal shelf for local library / watchlist titles on Home, with an arrow to view the full grid. */
@Composable
internal fun LibraryShelfRow(
    title: String,
    titles: LazyPagingItems<TitleSummary>,
    cardWidth: Dp,
    horizontalPadding: Dp,
    language: String,
    onSelect: (TitleSummary) -> Unit,
    onSeeAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (titles.itemCount == 0) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CategoryRowHeader(title = title, horizontalPadding = horizontalPadding, onSeeAll = onSeeAll)
        ShelfRow(
            contentPadding = gutters(horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            newestFirst = true,
        ) {
            items(titles.itemCount, key = titles.itemKey { it.id.value }) { index ->
                LibraryThumbnailCard(
                    title = titles.at(index),
                    language = language,
                    onSelect = onSelect,
                    modifier = Modifier.width(cardWidth),
                )
            }
        }
    }
}

/** A library title, or, while [title] loads, its empty place. */
@Composable
internal fun LibraryThumbnailCard(
    title: TitleSummary?,
    language: String,
    onSelect: (TitleSummary) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (title == null) {
        LibraryThumbnailPlace(modifier)
        return
    }
    val motion = rememberCardMotion()
    MediaCard(motion, { onSelect(title) }, libraryCardMenu(title, language), modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CardArtwork(motion, cornerRadius = 20.dp, modifier = Modifier.fillMaxWidth().aspectRatio(16f / 10f)) {
                TitleArtwork(title = title, modifier = Modifier.fillMaxSize().cardArtworkZoom(motion))
            }
            Column(Modifier.padding(horizontal = 4.dp)) {
                CardText(
                    text = title.name.resolve(language, fallback = title.originalTitle),
                    motion = motion,
                    style = MaterialTheme.typography.titleSmall,
                    restColor = MaterialTheme.colorScheme.onSurface,
                    liftColor = Color.White,
                    maxLines = 2,
                )
                title.year?.let { year ->
                    CardText(
                        text = year.toString(),
                        motion = motion,
                        style = MaterialTheme.typography.bodySmall,
                        restColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        liftColor = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

/** As tall as a [LibraryThumbnailCard] whose name takes one line, so the list hardly moves as titles come in. */
@Composable
private fun LibraryThumbnailPlace(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 10f)
                .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(20.dp)),
        )
        Column {
            Text("", style = MaterialTheme.typography.titleSmall)
            Text("", style = MaterialTheme.typography.bodySmall)
        }
    }
}
