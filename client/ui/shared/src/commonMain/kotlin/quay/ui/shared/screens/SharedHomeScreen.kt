package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.async.coroutines.awaitAsList
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.data.model.EpisodeProgressRef
import quay.data.model.EpisodeRef
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.resolveNextEpisodePivot
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.home.HomeUiState
import quay.ui.shared.tmdbArtworkUrl

private enum class HomeTab(val label: String) {
    FOR_YOU("For you"),
    MOVIES("Movies"),
    SHOWS("Shows"),
    WATCHLIST("Watchlist"),
}

private data class ContinueWatchingItem(
    val title: TitleSummary,
    val progressFraction: Float,
    val nextEpisodeHint: String?,
)

@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
fun SharedHomeScreen(
    homeState: HomeUiState,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onSelectTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
    language: String = "en",
) {
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableStateOf(HomeTab.FOR_YOU) }
    var trending by remember { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    var continueItems by remember { mutableStateOf<List<ContinueWatchingItem>>(emptyList()) }
    var watchlistedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(store.profileId, homeState.titles) {
        val db = store.session.database
        val pid = store.profileId.value
        val byId = homeState.titles.associateBy { it.id.value }
        val (cw, wl) = withContext(Dispatchers.IO) {
            val allProgress = runCatching { db.progressQueries.selectByProfile(pid).awaitAsList() }
                .getOrDefault(emptyList())
            val byTitle = allProgress.groupBy { it.title_id }
            val items = byTitle.mapNotNull { (tid, rows) ->
                val summary = byId[tid] ?: return@mapNotNull null
                if (summary.kind == TitleKind.SHOW) {
                    val eps = runCatching { db.titlesQueries.selectShowEpisodes(tid).awaitAsList() }
                        .getOrDefault(emptyList())
                    val refs = eps.map {
                        EpisodeRef(it.id, it.season_number.toInt(), it.episode_number.toInt(), it.video_id)
                    }
                    val progRefs = rows.mapNotNull { r ->
                        r.episode_id?.let { eid ->
                            eid to EpisodeProgressRef(eid, r.watched, r.position_seconds, r.updated_at.toString())
                        }
                    }.toMap()
                    val pivot = resolveNextEpisodePivot(refs, progRefs)
                    val pivotRow = pivot?.let { p -> eps.firstOrNull { it.id == p.episodeId } }
                    val pivotProg = pivot?.let { p -> rows.firstOrNull { it.episode_id == p.episodeId } }
                    val frac = pivotProg?.duration_seconds?.takeIf { it > 0.0 }
                        ?.let { (pivotProg.position_seconds / it).toFloat().coerceIn(0f, 1f) } ?: 0f
                    val epTitle = pivotRow?.name?.resolve(language).orEmpty()
                    val hint = pivot?.let { p ->
                        val code = "S${p.seasonNumber} E${p.episodeNumber}"
                        if (epTitle.isNotBlank()) "$code • $epTitle" else code
                    }
                    ContinueWatchingItem(summary, frac, hint)
                } else {
                    val latest = rows.maxByOrNull { it.updated_at } ?: return@mapNotNull null
                    if (latest.watched) return@mapNotNull null
                    val frac = latest.duration_seconds?.takeIf { it > 0.0 }
                        ?.let { (latest.position_seconds / it).toFloat().coerceIn(0f, 1f) } ?: 0f
                    ContinueWatchingItem(summary, frac, null)
                }
            }
            val wlRows = runCatching { db.preferencesQueries.selectWatchlisted(pid).awaitAsList() }
                .getOrDefault(emptyList())
                .toSet()
            items to wlRows
        }
        continueItems = cw
        watchlistedIds = wl
        trending = runCatching {
            platform.withApi { it.catalog.listTrendingCatalog().body().items }
        }.getOrDefault(emptyList())
    }

    fun openCatalogItem(item: CatalogItemDTO) {
        scope.launch {
            val importKind = when (item.kind) {
                CatalogItemDTO.Kind.MOVIE -> ImportTMDBInputBody.Kind.MOVIE
                CatalogItemDTO.Kind.SHOW -> ImportTMDBInputBody.Kind.SHOW
            }
            val imported = runCatching {
                platform.withApi {
                    it.catalog.importTMDBTitle(
                        ImportTMDBInputBody(kind = importKind, tmdbId = item.tmdbId),
                    ).body()
                }
            }.getOrNull()
            if (imported != null) onSelectTitle(imported.titleId)
        }
    }

    val filteredLibrary = remember(homeState.titles, selectedTab, watchlistedIds) {
        when (selectedTab) {
            HomeTab.FOR_YOU -> homeState.titles
            HomeTab.MOVIES -> homeState.titles.filter { it.kind == TitleKind.MOVIE }
            HomeTab.SHOWS -> homeState.titles.filter { it.kind == TitleKind.SHOW }
            HomeTab.WATCHLIST -> homeState.titles.filter { it.id.value in watchlistedIds }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val horizontalPad = if (maxWidth >= 840.dp) 28.dp else 16.dp
        val gridCols = when {
            maxWidth >= 1100.dp -> 6
            maxWidth >= 840.dp -> 5
            maxWidth >= 600.dp -> 4
            else -> 3
        }
        val posterWidth = when {
            maxWidth >= 840.dp -> 152.dp
            maxWidth >= 600.dp -> 136.dp
            else -> 116.dp
        }
        val cwWidth = when {
            maxWidth >= 840.dp -> 308.dp
            maxWidth >= 600.dp -> 276.dp
            else -> 244.dp
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = horizontalPad, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HomeTab.entries.forEach { tab ->
                        FilterChip(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }

            if (selectedTab == HomeTab.FOR_YOU && continueItems.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "Continue watching",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            items(continueItems, key = { "cw-${it.title.id.value}" }) { entry ->
                                ContinueWatchingCard(
                                    entry = entry,
                                    lang = language,
                                    cardWidth = cwWidth,
                                    onClick = { onSelectTitle(entry.title.id.value) },
                                )
                            }
                        }
                    }
                }
            }

            if (selectedTab == HomeTab.FOR_YOU && trending.isNotEmpty()) {
                item {
                    CatalogShelf(
                        title = "Trending now",
                        items = trending,
                        posterWidth = posterWidth,
                        onSelect = ::openCatalogItem,
                    )
                }
            }

            if (filteredLibrary.isNotEmpty()) {
                item {
                    Text(
                        text = if (selectedTab == HomeTab.WATCHLIST) "Your watchlist" else "Your library",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                val rows = filteredLibrary.chunked(gridCols)
                items(rows, key = { row -> row.joinToString("-") { it.id.value } }) { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        row.forEach { summary ->
                            LibraryPosterCard(
                                summary = summary,
                                lang = language,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectTitle(summary.id.value) },
                            )
                        }
                        repeat(gridCols - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun ContinueWatchingCard(entry: ContinueWatchingItem, lang: String, cardWidth: Dp, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val image = entry.title.backdrop?.let { tmdbArtworkUrl(it, "w780") }
        ?: entry.title.poster.resolve(lang)?.let { tmdbArtworkUrl(it, "w500") }
    Column(
        modifier = Modifier
            .width(cardWidth)
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
        ) {
            if (image != null) {
                AsyncImage(
                    model = image,
                    contentDescription = entry.title.originalTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)))),
            )
            if (entry.progressFraction > 0f) {
                LinearProgressIndicator(
                    progress = { entry.progressFraction },
                    modifier = Modifier.fillMaxWidth().height(3.dp).align(Alignment.BottomCenter),
                )
            }
        }
        Text(
            text = entry.title.name.resolve(lang, entry.title.originalTitle),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        entry.nextEpisodeHint?.let { hint ->
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun CatalogShelf(
    title: String,
    items: List<CatalogItemDTO>,
    posterWidth: Dp,
    onSelect: (CatalogItemDTO) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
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
    val shape = RoundedCornerShape(12.dp)
    val posterUrl = item.poster?.let { tmdbArtworkUrl(it, "w342") }
    Column(
        modifier = modifier
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
        ) {
            if (posterUrl != null) {
                AsyncImage(
                    model = posterUrl,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Text(
            text = item.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        item.year?.let { year ->
            Text(
                text = year.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LibraryPosterCard(
    summary: TitleSummary,
    lang: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    val posterUrl = summary.poster.resolve(lang)?.let { tmdbArtworkUrl(it, "w342") }
    Column(
        modifier = modifier
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
        ) {
            if (posterUrl != null) {
                AsyncImage(
                    model = posterUrl,
                    contentDescription = summary.originalTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Text(
            text = summary.name.resolve(lang, summary.originalTitle),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
