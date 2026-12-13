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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.api.generated.models.CatalogItemDTO
import quay.data.db.SelectByProfile
import quay.data.model.EpisodeProgressRef
import quay.data.model.EpisodeRef
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.resolveNextEpisodePivot
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.TitleArtwork
import quay.ui.shared.home.HomeUiState

private enum class HomeTab(val label: String) {
    FOR_YOU("For you"),
    MOVIES("Movies"),
    SHOWS("Shows"),
    WATCHLIST("Watchlist"),
}

private data class ContinueWatchingItem(
    val title: TitleSummary,
    val progressFraction: Float?,
    val nextEpisodeHint: String?,
)

private data class HomeFeeds(
    val continueWatching: List<ContinueWatchingItem>,
    val trending: List<CatalogItemDTO>,
    val becauseYouWatched: Pair<String, List<CatalogItemDTO>>?,
    val watchlistedIds: Set<String>,
)

@Composable
private fun rememberHomeFeeds(
    titles: List<TitleSummary>,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    language: String,
): HomeFeeds {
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
    var continueWatching by remember { mutableStateOf<List<ContinueWatchingItem>>(emptyList()) }

    LaunchedEffect(platform) {
        trending = runCatching {
            platform.withApi { it.catalog.listTrendingCatalog().body().items }
        }.getOrDefault(emptyList())
    }
    val seedTitle = remember(titles, progressRows) {
        val recentId = progressRows.firstOrNull()?.title_id
        titles.firstOrNull { it.id.value == recentId } ?: titles.firstOrNull()
    }
    LaunchedEffect(seedTitle?.id?.value) {
        val target = seedTitle ?: return@LaunchedEffect
        val recs = runCatching {
            platform.withApi { it.catalog.listTitleRecommendations(target.id.value).body().items }
        }.getOrDefault(emptyList())
        becauseYouWatched =
            recs.takeIf { it.isNotEmpty() }?.let { target.name.resolve(language, target.originalTitle) to it }
    }
    LaunchedEffect(titles, progressRows, language) {
        continueWatching = resolveContinueWatching(store, titles, progressRows, language)
    }
    return HomeFeeds(continueWatching, trending, becauseYouWatched, watchlistedIds.toSet())
}

/**
 * Orders titles by their most recent progress. Shows resume at the next-episode pivot (and drop out once the
 * finale is watched); movies drop out once watched.
 */
private suspend fun resolveContinueWatching(
    store: ProfileSyncStore,
    titles: List<TitleSummary>,
    progressRows: List<SelectByProfile>,
    language: String,
): List<ContinueWatchingItem> = withContext(Dispatchers.IO) {
    val db = store.session.database
    val byId = titles.associateBy { it.id.value }
    progressRows.groupBy { it.title_id }.mapNotNull { (titleId, rows) ->
        val summary = byId[titleId] ?: return@mapNotNull null
        if (summary.kind == TitleKind.SHOW) {
            val episodes = runCatching { db.titlesQueries.selectShowEpisodes(titleId).awaitAsList() }
                .getOrDefault(emptyList())
            val refs = episodes.map {
                EpisodeRef(it.id, it.season_number.toInt(), it.episode_number.toInt(), it.video_id)
            }
            val progress = rows.mapNotNull { row ->
                row.episode_id?.let {
                    EpisodeProgressRef(it, row.watched, row.position_seconds, row.updated_at.toString())
                }
            }.associateBy { it.episodeId }
            val pivot = resolveNextEpisodePivot(refs, progress) ?: return@mapNotNull null
            val pivotProgress = rows.firstOrNull { it.episode_id == pivot.episodeId }
            if (pivotProgress?.watched == true) return@mapNotNull null
            val episodeName = episodes.firstOrNull { it.id == pivot.episodeId }?.name?.resolve(language).orEmpty()
            val code = "S${pivot.seasonNumber} E${pivot.episodeNumber}"
            ContinueWatchingItem(
                title = summary,
                progressFraction = pivotProgress?.fraction(),
                nextEpisodeHint = if (episodeName.isNotBlank()) "$code · $episodeName" else code,
            )
        } else {
            val latest = rows.first()
            if (latest.watched || latest.position_seconds <= 0.0) return@mapNotNull null
            ContinueWatchingItem(summary, latest.fraction(), null)
        }
    }
}

private fun SelectByProfile.fraction(): Float? = duration_seconds?.takeIf { it > 0.0 }
    ?.let { (position_seconds / it).toFloat().coerceIn(0f, 1f) }
    ?.takeIf { it > 0f }

private fun filterLibrary(titles: List<TitleSummary>, tab: HomeTab, watchlistedIds: Set<String>) = when (tab) {
    HomeTab.FOR_YOU -> titles
    HomeTab.MOVIES -> titles.filter { it.kind == TitleKind.MOVIE }
    HomeTab.SHOWS -> titles.filter { it.kind == TitleKind.SHOW }
    HomeTab.WATCHLIST -> titles.filter { it.id.value in watchlistedIds }
}

private fun filterTrending(items: List<CatalogItemDTO>, tab: HomeTab) = when (tab) {
    HomeTab.FOR_YOU -> items
    HomeTab.MOVIES -> items.filter { it.kind == CatalogItemDTO.Kind.MOVIE }
    HomeTab.SHOWS -> items.filter { it.kind == CatalogItemDTO.Kind.SHOW }
    HomeTab.WATCHLIST -> emptyList()
}

@Suppress("LongMethod")
@Composable
fun SharedHomeScreen(
    homeState: HomeUiState,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onSelectTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val language = contentLanguage()
    var tab by rememberSaveable { mutableStateOf(HomeTab.FOR_YOU) }
    val feeds = rememberHomeFeeds(homeState.titles, store, platform, language)
    val scope = rememberCoroutineScope()
    val library = remember(homeState.titles, tab, feeds.watchlistedIds) {
        filterLibrary(homeState.titles, tab, feeds.watchlistedIds)
    }
    val trending = remember(feeds.trending, tab) { filterTrending(feeds.trending, tab) }
    val openCatalogItem: (CatalogItemDTO) -> Unit = { item ->
        scope.launch { importCatalogItem(platform, item)?.let(onSelectTitle) }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
    ) {
        val pad = adaptiveHorizontalPadding(maxWidth)
        val columns = adaptiveColumns(maxWidth, compact = 2)
        val posterWidth = if (maxWidth >= 840.dp) 152.dp else 128.dp
        val cardWidth = if (maxWidth >= 840.dp) 300.dp else 232.dp

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pad),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(HomeTab.entries) { entry ->
                        FilterChip(selected = tab == entry, onClick = { tab = entry }, label = { Text(entry.label) })
                    }
                }
            }
            if (tab == HomeTab.FOR_YOU && feeds.continueWatching.isNotEmpty()) {
                item {
                    ContinueWatchingRow(
                        items = feeds.continueWatching,
                        cardWidth = cardWidth,
                        horizontalPadding = pad,
                        language = language,
                        onSelect = onSelectTitle,
                    )
                }
            }
            if (trending.isNotEmpty()) {
                item {
                    CatalogShelf(
                        title = "Trending now",
                        items = trending,
                        posterWidth = posterWidth,
                        horizontalPadding = pad,
                        onSelect = openCatalogItem,
                    )
                }
            }
            if (tab == HomeTab.FOR_YOU) {
                feeds.becauseYouWatched?.let { (seedName, recs) ->
                    item {
                        CatalogShelf(
                            title = "Because you watched $seedName",
                            items = recs,
                            posterWidth = posterWidth,
                            horizontalPadding = pad,
                            onSelect = openCatalogItem,
                        )
                    }
                }
            }
            item {
                Text(
                    text = if (tab == HomeTab.WATCHLIST) "Your watchlist" else "Your library",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = pad),
                )
            }
            when {
                homeState.isLoading -> item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                library.isEmpty() -> item {
                    Text(
                        text = if (tab == HomeTab.WATCHLIST) {
                            "Titles you add to your watchlist appear here."
                        } else {
                            "Search for films or shows to add them to your library."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = pad),
                    )
                }

                else -> items(library.chunked(columns), key = { row -> row.joinToString("-") { it.id.value } }) { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = pad),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (title in row) {
                            LibraryThumbnailCard(
                                title = title,
                                language = language,
                                onClick = { onSelectTitle(title.id.value) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun ContinueWatchingRow(
    items: List<ContinueWatchingItem>,
    cardWidth: Dp,
    horizontalPadding: Dp,
    language: String,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Continue watching",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = horizontalPadding),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items, key = { it.title.id.value }) { entry ->
                val shape = RoundedCornerShape(20.dp)
                Column(
                    modifier = Modifier.width(cardWidth).clip(shape).clickable { onSelect(entry.title.id.value) },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                            .clip(shape)
                            .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
                    ) {
                        TitleArtwork(
                            title = entry.title,
                            modifier = Modifier.fillMaxSize(),
                            shape = shape,
                            shared = false,
                        )
                        entry.progressFraction?.let { fraction ->
                            WatchProgressBar(fraction, Modifier.align(Alignment.BottomStart))
                        }
                    }
                    Column(Modifier.padding(horizontal = 4.dp)) {
                        Text(
                            text = entry.title.name.resolve(language, entry.title.originalTitle),
                            style = MaterialTheme.typography.titleSmall,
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
            }
        }
    }
}

@Composable
internal fun WatchProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth().height(3.dp).background(Color.White.copy(alpha = 0.25f))) {
        Box(Modifier.fillMaxWidth(fraction).height(3.dp).background(Color.White))
    }
}

@Composable
private fun LibraryThumbnailCard(
    title: TitleSummary,
    language: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier.clip(shape).clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TitleArtwork(
            title = title,
            modifier = Modifier.fillMaxWidth()
                .aspectRatio(16f / 10f)
                .clip(shape)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
            shape = shape,
        )
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(
                text = title.name.resolve(language, fallback = title.originalTitle),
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
