package quay.ui.shared.screens

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HeroItemDTO
import quay.api.generated.models.HomeRowDTO
import quay.data.db.SelectByProfile
import quay.data.db.SelectShowEpisodes
import quay.data.model.EpisodeProgressRef
import quay.data.model.EpisodeRef
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.resolvePlayablePivot
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.home_retry_suggestions
import quay.ui.resources.home_your_library
import quay.ui.resources.home_your_watchlist
import quay.ui.resources.title_continue_watching
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.TitleArtwork
import quay.ui.shared.gutters
import quay.ui.shared.home.HomeUiState
import quay.ui.shared.pagePadding
import quay.ui.shared.pageSides
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.pageItems
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tv.tvSnapScroll

/** One Continue watching entry: the title, how far along it is, and the next episode to play for shows. */
data class ContinueWatchingItem(val title: TitleSummary, val progressFraction: Float?, val nextEpisodeHint: String?)

private const val NO_NEXT_PAGE = -1L

/** The personalized Home feed: hero items plus paged rows, as loaded by [rememberHomeFeedState]. */
data class HomeFeedState(
    val heroes: List<HeroItemDTO>,
    val heroesLoading: Boolean,
    val rows: List<HomeRowDTO>,
    val nextPage: Long?,
    val failed: Boolean,
    val loadNextPage: () -> Unit,
)

/** List item key of the footer that loads feed [page] when it becomes visible. */
fun feedPageKey(page: Long) = "feed-page-$page"

/** Home feed pages loaded so far, kept across navigation and configuration changes. */
class HomePages : ViewModel() {
    val heroes = mutableStateOf<List<HeroItemDTO>>(emptyList())
    val rows = mutableStateOf<List<HomeRowDTO>>(emptyList())
    val nextPage = mutableLongStateOf(0L)
    val failed = mutableStateOf(false)
}

/**
 * Loads the Home hero and feed rows. The next page loads once the list item keyed [feedPageKey] for it is visible
 * in [listState].
 */
@Composable
fun rememberHomeFeedState(
    listState: LazyListState,
    titles: List<TitleSummary>,
    platform: QuayPlatformBridge,
    language: String,
    langTag: String,
    disliked: DislikedTitles,
    pages: HomePages = viewModel(key = langTag) { HomePages() },
): HomeFeedState {
    val scope = rememberCoroutineScope()
    var heroes by pages.heroes
    var rows by pages.rows
    var nextPage by pages.nextPage
    var loadingMore by remember(platform, langTag) { mutableStateOf(false) }
    var failed by pages.failed
    var heroesLoading by remember(platform, langTag) { mutableStateOf(heroes.isEmpty()) }

    LaunchedEffect(platform, langTag) {
        if (heroes.isEmpty()) {
            heroes = runCatching {
                platform.withApi { it.home.listHomeHero(lang = langTag).body().items }
            }.getOrDefault(emptyList())
        }
        heroesLoading = false
    }

    suspend fun loadNextPage() {
        val page = nextPage
        if (page == NO_NEXT_PAGE || loadingMore) return
        loadingMore = true
        try {
            val response = platform.withApi { it.home.listHomeFeed(page = page, lang = langTag).body() }
            val previousRows = if (page == 0L) emptyList() else rows
            val seen = previousRows.map { it.source to it.title }.toHashSet()
            rows = previousRows + response.rows.filter { seen.add(it.source to it.title) }
            nextPage = response.nextPage?.takeIf { it > page } ?: NO_NEXT_PAGE
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (page == 0L && rows.isEmpty()) {
                rows = fallbackTrendingRow(platform, langTag)
            }
            failed = true
        } finally {
            loadingMore = false
        }
    }

    LaunchedEffect(listState, platform, langTag, nextPage, failed) {
        if (failed || nextPage == NO_NEXT_PAGE) return@LaunchedEffect
        if (nextPage != 0L) {
            val key = feedPageKey(nextPage)
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.key == key } }.first { it }
        }
        loadNextPage()
    }

    val effectiveHeroes = remember(heroes, titles, language, disliked) {
        visibleHomeHeroes(heroes, titles, language, disliked)
    }
    val effectiveRows = remember(rows, disliked) { filterHomeRows(rows, disliked.catalogIds) }

    return HomeFeedState(
        heroes = effectiveHeroes,
        heroesLoading = heroesLoading,
        rows = effectiveRows,
        nextPage = nextPage.takeIf { it >= 0L },
        failed = failed,
        loadNextPage = { scope.launch { loadNextPage() } },
    )
}

private fun visibleHomeHeroes(
    heroes: List<HeroItemDTO>,
    titles: List<TitleSummary>,
    language: String,
    disliked: DislikedTitles,
): List<HeroItemDTO> =
    heroes.filterNot { it.titleId in disliked.libraryIds || (it.kind.value to it.tmdbId) in disliked.catalogIds }
        .ifEmpty { fallbackLibraryHeroes(titles.filterNot { it.id.value in disliked.libraryIds }, language) }

private fun filterHomeRows(rows: List<HomeRowDTO>, disliked: Set<Pair<String, Int>>): List<HomeRowDTO> =
    rows.mapNotNull { row ->
        val items = row.items.filterNot { (it.kind.value to it.tmdbId) in disliked }
        items.takeIf { it.isNotEmpty() }?.let { row.copy(items = it) }
    }

private suspend fun fallbackTrendingRow(platform: QuayPlatformBridge, langTag: String): List<HomeRowDTO> {
    val items = try {
        platform.withApi { it.catalog.listTrendingCatalog(lang = langTag).body().items }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
    if (items.isEmpty()) return emptyList()
    return listOf(
        HomeRowDTO(
            title = "Trending now",
            style = HomeRowDTO.Style.POSTER,
            source = "trending/all/week",
            items = items,
        ),
    )
}

private fun fallbackLibraryHeroes(titles: List<TitleSummary>, language: String): List<HeroItemDTO> =
    titles.filter { !it.backdrop.isNullOrBlank() || it.poster.resolve(language).isNotBlank() }
        .take(5)
        .map { title ->
            HeroItemDTO(
                genres = emptyList(),
                kind = if (title.kind == TitleKind.SHOW) HeroItemDTO.Kind.SHOW else HeroItemDTO.Kind.MOVIE,
                name = title.name.resolve(language, title.originalTitle),
                originalTitle = title.originalTitle,
                overview = "",
                previewStartSeconds = 0.0,
                tmdbId = 0,
                voteAverage = 0.0,
                backdrop = title.backdrop,
                logo = title.logo.resolve(language).takeIf { it.isNotBlank() },
                poster = title.poster.resolve(language).takeIf { it.isNotBlank() },
                titleId = title.id.value,
                year = title.year,
            )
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
): List<ContinueWatchingItem> = withContext(IoDispatcher) {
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
            val pivot = resolvePlayablePivot(refs, progress) ?: return@mapNotNull null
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

/** The episode or movie that Play on a hero item starts, or null when it has nothing playable. */
suspend fun resolveHeroPlayback(store: ProfileSyncStore, hero: HeroItemDTO): PlaybackRequest? {
    val titleId = hero.titleId ?: return null
    val fallbackVideoId = hero.previewVideoId ?: return null
    if (hero.kind != HeroItemDTO.Kind.SHOW) {
        return PlaybackRequest(titleId, null, fallbackVideoId, hero.name, null)
    }
    return withContext(IoDispatcher) {
        val episodes = runCatching { store.session.database.titlesQueries.selectShowEpisodes(titleId).awaitAsList() }
            .getOrDefault(emptyList())
        resolveShowPlayback(store, titleId, hero.name, episodes)
    }
}

/**
 * The episode of a show that playing it starts: the one the title page's Watch now plays ([resolveNextEpisode]),
 * the next one to watch, resuming one in progress, or the latest once the profile has caught up.
 */
internal suspend fun resolveShowPlayback(
    store: ProfileSyncStore,
    titleId: String,
    name: String,
    episodes: List<SelectShowEpisodes>,
): PlaybackRequest? {
    val progressRows = runCatching {
        store.session.database.progressQueries.selectForTitle(store.profileId.value, titleId).awaitAsList()
    }.getOrDefault(emptyList())
    val progress = progressRows.mapNotNull { row -> row.episode_id?.let { it to row } }.toMap()
    val next = resolveNextEpisode(episodes, progress) ?: return null
    val videoId = next.video_id ?: return null
    val subtitle = episodeCode(next.season_number, next.episode_number)
    return PlaybackRequest(titleId, next.id, videoId, name, subtitle)
}

/** Observes the profile's progress and resolves the Continue watching row from it. */
@Composable
fun rememberContinueWatching(
    store: ProfileSyncStore,
    titles: List<TitleSummary>,
    language: String,
): List<ContinueWatchingItem> {
    val progressRows by remember(store) {
        store.session.database.progressQueries.selectByProfile(store.profileId.value)
            .asFlow()
            .mapToList(IoDispatcher)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    var continueWatching by remember(store) { mutableStateOf<List<ContinueWatchingItem>>(emptyList()) }
    LaunchedEffect(titles, progressRows, language) {
        continueWatching = resolveContinueWatching(store, titles, progressRows, language)
    }
    return continueWatching
}

/** Observes the library titles on the profile's watchlist. */
@Composable
fun rememberWatchlisted(store: ProfileSyncStore, titles: List<TitleSummary>): List<TitleSummary> {
    val watchlistedIds by remember(store) {
        store.session.database.preferencesQueries.selectWatchlisted(store.profileId.value)
            .asFlow()
            .mapToList(IoDispatcher)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    return remember(titles, watchlistedIds) {
        val ids = watchlistedIds.toSet()
        titles.filter { it.id.value in ids }
    }
}

private data class HomeScreenCallbacks(
    val onSelectTitle: (String) -> Unit,
    val onOpenCategory: (title: String, source: String) -> Unit,
    val onOpenCatalogItem: (CatalogItemDTO) -> Unit,
    val onOpenHeroDetails: (HeroItemDTO) -> Unit,
    val onPlayHeroTitle: (HeroItemDTO) -> Unit,
)

@Composable
fun SharedHomeScreen(
    homeState: HomeUiState,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onSelectTitle: (String) -> Unit,
    onOpenCategory: (title: String, source: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val language = contentLanguage()
    val langTag = tmdbLanguageTag()
    val scope = rememberCoroutineScope()
    // Home's rows, by key: the shelf it was at is found again where more shelves load in above it.
    val itemKeys = remember { PageItemKeys() }
    val listState = rememberPageListState(itemKeys)

    val continueWatching = rememberContinueWatching(store, homeState.titles, language)
    val watchlisted = rememberWatchlisted(store, homeState.titles)
    val feed = rememberHomeFeedState(listState, homeState.titles, platform, language, langTag, dislikedTitles(store))
    val heroVisible by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex == 0 }
    }

    val callbacks = HomeScreenCallbacks(
        onSelectTitle = onSelectTitle,
        onOpenCategory = onOpenCategory,
        onOpenCatalogItem = { item ->
            scope.launch { importCatalogItem(platform, item)?.let(onSelectTitle) }
        },
        onOpenHeroDetails = { hero ->
            scope.launch { resolveHeroTitleId(platform, hero)?.let(onSelectTitle) }
        },
        onPlayHeroTitle = { hero ->
            scope.launch {
                val request = resolveHeroPlayback(store, hero)
                if (request != null) {
                    platform.play(request)
                } else {
                    resolveHeroTitleId(platform, hero)?.let(onSelectTitle)
                }
            }
        },
    )

    ProvideTitleActions(store, platform, onSelectTitle) {
        HomeScreenBody(
            homeState = homeState,
            continueWatching = continueWatching,
            watchlisted = watchlisted,
            feed = feed,
            heroVisible = heroVisible,
            listState = listState,
            itemKeys = itemKeys,
            language = language,
            platform = platform,
            store = store,
            callbacks = callbacks,
            modifier = modifier,
        )
    }
}

@Composable
private fun HomeScreenBody(
    homeState: HomeUiState,
    continueWatching: List<ContinueWatchingItem>,
    watchlisted: List<TitleSummary>,
    feed: HomeFeedState,
    heroVisible: Boolean,
    listState: LazyListState,
    itemKeys: PageItemKeys,
    language: String,
    platform: QuayPlatformBridge,
    store: ProfileSyncStore,
    callbacks: HomeScreenCallbacks,
    modifier: Modifier = Modifier,
) {
    // Home runs under the rail and the system bars: the hero to every edge, rows scrolling under the rail.
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val page = pagePadding()
        val direction = LocalLayoutDirection.current
        val contentWidth = maxWidth - page.calculateStartPadding(direction) - page.calculateEndPadding(direction)
        val wide = contentWidth >= 840.dp
        val pad = adaptiveHorizontalPadding(contentWidth)
        val posterWidth = if (wide) 152.dp else 128.dp
        val cardWidth = if (wide) 300.dp else 232.dp
        val libraryCardWidth = if (wide) 248.dp else 188.dp
        val watchlistTitle = quayString(Res.string.home_your_watchlist)
        val libraryTitle = quayString(Res.string.home_your_library)
        // Short of what the bottom bar and the system bars cover, so the hero's buttons stay clear of them.
        val heroHeight = homeHeroHeight(wide, maxHeight - page.calculateBottomPadding())

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().tvSnapScroll(listState, Orientation.Vertical),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            contentPadding = PaddingValues(bottom = page.calculateBottomPadding() + 24.dp),
        ) {
            pageItems(itemKeys) {
                if (feed.heroes.isNotEmpty()) {
                    item(key = "hero") {
                        HomeHeroCarousel(
                            items = feed.heroes,
                            heroVisible = heroVisible,
                            wideLayout = wide,
                            height = heroHeight,
                            horizontalPadding = pad,
                            platform = platform,
                            store = store,
                            onOpenDetails = callbacks.onOpenHeroDetails,
                            onPlayPreviewTitle = callbacks.onPlayHeroTitle,
                        )
                    }
                } else if (feed.heroesLoading) {
                    item(key = "hero-loading") { HeroSkeleton(heroHeight, wide, pad) }
                } else {
                    item(key = "top-spacer") {
                        Spacer(Modifier.height(page.calculateTopPadding() + 8.dp))
                    }
                }

                if (continueWatching.isNotEmpty()) {
                    item(key = "continue-watching") {
                        ContinueWatchingRow(
                            items = continueWatching,
                            cardWidth = cardWidth,
                            horizontalPadding = pad,
                            language = language,
                            onSelect = callbacks.onSelectTitle,
                        )
                    }
                }

                if (watchlisted.isNotEmpty()) {
                    item(key = "watchlist") {
                        LibraryShelfRow(
                            title = watchlistTitle,
                            titles = watchlisted,
                            cardWidth = libraryCardWidth,
                            horizontalPadding = pad,
                            language = language,
                            onSelect = callbacks.onSelectTitle,
                            onSeeAll = { callbacks.onOpenCategory(watchlistTitle, LOCAL_WATCHLIST_SOURCE) },
                        )
                    }
                }

                when {
                    homeState.isLoading -> item(key = "library-loading") {
                        SkeletonShelf(cardWidth = libraryCardWidth, aspectRatio = 16f / 10f, horizontalPadding = pad)
                    }

                    homeState.titles.isNotEmpty() -> item(key = "library") {
                        LibraryShelfRow(
                            title = libraryTitle,
                            titles = homeState.titles,
                            cardWidth = libraryCardWidth,
                            horizontalPadding = pad,
                            language = language,
                            onSelect = callbacks.onSelectTitle,
                            onSeeAll = { callbacks.onOpenCategory(libraryTitle, LOCAL_LIBRARY_SOURCE) },
                        )
                    }
                }

                items(feed.rows, key = { row -> "${row.source}|${row.title}" }) { row ->
                    HomeFeedRow(
                        row = row,
                        posterWidth = posterWidth,
                        cardWidth = cardWidth,
                        horizontalPadding = pad,
                        onSelect = callbacks.onOpenCatalogItem,
                        onSeeAll = { callbacks.onOpenCategory(row.title, row.source) },
                    )
                }

                feedLoadingItems(feed, posterWidth, cardWidth, pad)
            }
        }
    }
}

/**
 * Shimmering shelves while the feed loads: a short run in the feed's usual rhythm before the first page, then
 * one shelf as the footer that fetches the next page when it scrolls into view.
 */
private fun LazyListScope.feedLoadingItems(feed: HomeFeedState, posterWidth: Dp, cardWidth: Dp, pad: Dp) {
    if (feed.rows.isEmpty() && feed.nextPage == 0L && !feed.failed) {
        items(2, key = { "feed-loading-$it" }) { index ->
            SkeletonShelf(
                cardWidth = if (index % 2 == 0) cardWidth else posterWidth,
                aspectRatio = if (index % 2 == 0) 16f / 9f else 2f / 3f,
                horizontalPadding = pad,
            )
        }
    }
    feed.nextPage?.let { page ->
        item(key = feedPageKey(page)) {
            if (feed.failed) {
                Box(Modifier.padding(pageSides())) {
                    PaginationFooter(
                        loading = false,
                        failed = true,
                        quayString(Res.string.home_retry_suggestions),
                        feed.loadNextPage,
                    )
                }
            } else {
                SkeletonShelf(cardWidth = posterWidth, aspectRatio = 2f / 3f, horizontalPadding = pad)
            }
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
            text = quayString(Res.string.title_continue_watching),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.padding(gutters(horizontalPadding)),
        )
        ShelfRow(
            contentPadding = gutters(horizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items, key = { it.title.id.value }) { entry ->
                ContinueWatchingCard(
                    entry = entry,
                    language = language,
                    onClick = { onSelect(entry.title.id.value) },
                    modifier = Modifier.width(cardWidth),
                )
            }
        }
    }
}

/**
 * One Continue watching card: the title's still with its progress, then its name and the episode to resume. The
 * card is as tall as its caption needs, so no line is ever cut, and only the artwork reacts to hover and press.
 */
@Composable
internal fun ContinueWatchingCard(
    entry: ContinueWatchingItem,
    language: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = rememberCardMotion()
    val name = entry.title.name.resolve(language, entry.title.originalTitle)
    val menu = CardMenuContent(
        header = CardMenuHeader(name, entry.nextEpisodeHint, titleArtworkUrl(entry.title)),
        actions = titleCardActions(
            ref = TitleRef.Library(entry.title.id.value),
            name = name,
            playable = true,
            inProgress = entry.progressFraction != null,
        ),
    )
    MediaCard(motion, onClick, menu, modifier) {
        ContinueWatchingCardContent(entry, name, motion)
    }
}

@Composable
private fun ContinueWatchingCardContent(entry: ContinueWatchingItem, name: String, motion: CardMotion) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CardArtwork(motion, cornerRadius = 20.dp, modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            TitleArtwork(title = entry.title, modifier = Modifier.fillMaxSize().cardArtworkZoom(motion))
            entry.progressFraction?.let { fraction ->
                WatchProgressBar(fraction, Modifier.align(Alignment.BottomStart), motion)
            }
        }
        Column(Modifier.padding(horizontal = 4.dp)) {
            CardText(
                text = name,
                motion = motion,
                style = MaterialTheme.typography.titleSmall,
                restColor = MaterialTheme.colorScheme.onSurface,
                liftColor = Color.White,
            )
            entry.nextEpisodeHint?.let { hint ->
                CardText(
                    text = hint,
                    motion = motion,
                    style = MaterialTheme.typography.bodySmall,
                    restColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    liftColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
