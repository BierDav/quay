package io.github.bierdav.quay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.TitleArtwork
import quay.ui.shared.home.HomeUiState

private enum class PhoneHomeFilter(val label: String) {
    ALL("For you"),
    MOVIES("Movies"),
    SHOWS("Shows"),
    WATCHLIST("Watchlist"),
}

private data class HomeFeeds(
    val continueWatching: List<Pair<TitleSummary, Float?>>,
    val trending: List<CatalogItemDTO>,
    val becauseYouWatched: Pair<String, List<CatalogItemDTO>>?,
    val watchlistedIds: Set<String>,
)

@Composable
private fun rememberHomeFeeds(titles: List<TitleSummary>, store: ProfileSyncStore, phoneAuth: PhoneAuth): HomeFeeds {
    val progressRows by remember(store) {
        store.session.database.progressQueries.selectByProfile(store.profileId.value)
            .asFlow()
            .mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val watchlistedIds by remember(store) {
        store.session.database.preferencesQueries.selectWatchlisted(store.profileId.value)
            .asFlow()
            .mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    var trending by remember { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    var becauseYouWatched by remember { mutableStateOf<Pair<String, List<CatalogItemDTO>>?>(null) }

    LaunchedEffect(Unit) {
        trending = runCatching {
            phoneAuth.withSignedInApi { it.catalog.listTrendingCatalog().body().items }
        }.getOrDefault(emptyList())
    }
    val seedTitle = remember(titles, progressRows) {
        val recentId = progressRows.firstOrNull()?.title_id
        titles.firstOrNull { it.id.value == recentId } ?: titles.firstOrNull()
    }
    LaunchedEffect(seedTitle?.id?.value) {
        val target = seedTitle ?: return@LaunchedEffect
        val recs = runCatching {
            phoneAuth.withSignedInApi { it.catalog.listTitleRecommendations(target.id.value).body().items }
        }.getOrDefault(emptyList())
        if (recs.isNotEmpty()) {
            becauseYouWatched = target.name.resolve("en", target.originalTitle) to recs
        }
    }
    val continueWatching = remember(titles, progressRows) {
        val byId = titles.associateBy { it.id.value }
        progressRows.filter { it.position_seconds > 0.0 && !it.watched }
            .distinctBy { it.title_id }
            .mapNotNull { row ->
                val title = byId[row.title_id] ?: return@mapNotNull null
                val fraction = row.duration_seconds?.takeIf { it > 0.0 }
                    ?.let { (row.position_seconds / it).toFloat().coerceIn(0f, 1f) }
                title to fraction
            }
    }
    return HomeFeeds(continueWatching, trending, becauseYouWatched, watchlistedIds.toSet())
}

private fun filterLibrary(
    titles: List<TitleSummary>,
    filter: PhoneHomeFilter,
    watchlistedIds: Set<String>,
): List<TitleSummary> = when (filter) {
    PhoneHomeFilter.ALL -> titles
    PhoneHomeFilter.MOVIES -> titles.filter { it.kind == TitleKind.MOVIE }
    PhoneHomeFilter.SHOWS -> titles.filter { it.kind == TitleKind.SHOW }
    PhoneHomeFilter.WATCHLIST -> titles.filter { it.id.value in watchlistedIds }
}

private fun filterTrending(items: List<CatalogItemDTO>, filter: PhoneHomeFilter): List<CatalogItemDTO> = when (filter) {
    PhoneHomeFilter.MOVIES -> items.filter { it.kind == CatalogItemDTO.Kind.MOVIE }
    PhoneHomeFilter.SHOWS -> items.filter { it.kind == CatalogItemDTO.Kind.SHOW }
    PhoneHomeFilter.WATCHLIST -> emptyList()
    PhoneHomeFilter.ALL -> items
}

private suspend fun importCatalogItem(phoneAuth: PhoneAuth, item: CatalogItemDTO): String? = runCatching {
    phoneAuth.withSignedInApi { api ->
        val kind = if (item.kind == CatalogItemDTO.Kind.SHOW) {
            ImportTMDBInputBody.Kind.SHOW
        } else {
            ImportTMDBInputBody.Kind.MOVIE
        }
        api.catalog.importTMDBTitle(ImportTMDBInputBody(kind, item.tmdbId)).body().titleId
    }
}.getOrNull()

@Composable
internal fun PhoneHomeScreen(
    state: HomeUiState,
    store: ProfileSyncStore,
    phoneAuth: PhoneAuth,
    onSelectTitle: (String) -> Unit,
) {
    var filter by rememberSaveable { mutableStateOf(PhoneHomeFilter.ALL) }
    val feeds = rememberHomeFeeds(state.titles, store, phoneAuth)
    val scope = rememberCoroutineScope()
    val filteredLibrary = remember(state.titles, filter, feeds.watchlistedIds) {
        filterLibrary(state.titles, filter, feeds.watchlistedIds)
    }
    val filteredTrending = remember(feeds.trending, filter) { filterTrending(feeds.trending, filter) }
    val openCatalogItem: (CatalogItemDTO) -> Unit = { item ->
        scope.launch { importCatalogItem(phoneAuth, item)?.let(onSelectTitle) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
    ) {
        item {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(PhoneHomeFilter.entries) { entry ->
                    FilterChip(
                        selected = filter == entry,
                        onClick = { filter = entry },
                        label = { Text(entry.label) },
                    )
                }
            }
        }
        if (filter == PhoneHomeFilter.ALL && feeds.continueWatching.isNotEmpty()) {
            item { ContinueWatchingRow(items = feeds.continueWatching, onSelect = onSelectTitle) }
        }
        if (filteredTrending.isNotEmpty()) {
            item {
                CatalogRecommendationRow(
                    title = "Top picks for you",
                    items = filteredTrending,
                    onSelect = openCatalogItem,
                )
            }
        }
        if (filter == PhoneHomeFilter.ALL) {
            feeds.becauseYouWatched?.let { (seedName, recs) ->
                item {
                    CatalogRecommendationRow(
                        title = "Because you watched $seedName",
                        items = recs,
                        onSelect = openCatalogItem,
                    )
                }
            }
        }
        item {
            Text(
                text = if (filter == PhoneHomeFilter.WATCHLIST) "Your watchlist" else "Your library",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
        }
        if (state.isLoading) {
            item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        } else {
            val rows = filteredLibrary.chunked(2)
            items(rows) { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for (title in pair) {
                        LibraryThumbnailCard(
                            title = title,
                            onClick = { onSelectTitle(title.id.value) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun ContinueWatchingRow(items: List<Pair<TitleSummary, Float?>>, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Continue watching",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items, key = { it.first.id.value }) { (title, fraction) ->
                val shape = RoundedCornerShape(20.dp)
                val name = title.name.resolve("en", title.originalTitle)
                Column(
                    modifier = Modifier.width(232.dp).clip(shape).clickable { onSelect(title.id.value) },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                            .clip(shape)
                            .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
                    ) {
                        TitleArtwork(title = title, modifier = Modifier.fillMaxSize(), shape = shape, shared = false)
                        if (fraction != null) {
                            Box(
                                modifier = Modifier.align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .background(Color.White.copy(alpha = 0.25f)),
                            ) {
                                Box(Modifier.fillMaxWidth(fraction).height(3.dp).background(Color.White))
                            }
                        }
                    }
                    Text(
                        text = name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun LibraryThumbnailCard(title: TitleSummary, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val name = title.name.resolve("en", fallback = title.originalTitle)
    val thumbShape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier.clip(thumbShape).clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TitleArtwork(
            title = title,
            modifier = Modifier.fillMaxWidth()
                .aspectRatio(16f / 10f)
                .clip(thumbShape)
                .border(1.dp, Color.White.copy(alpha = 0.14f), thumbShape),
            shape = thumbShape,
        )
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            title.year?.let { year ->
                Text(
                    text = year.toString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
