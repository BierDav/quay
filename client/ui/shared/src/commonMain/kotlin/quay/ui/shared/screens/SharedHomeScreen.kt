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
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HeroItemDTO
import quay.api.generated.models.HomeRowDTO
import quay.data.db.WatchProgress
import quay.data.model.EpisodeProgressRef
import quay.data.model.EpisodeRef
import quay.data.model.ProfileId
import quay.data.model.ShowEpisode
import quay.data.model.StartedTitle
import quay.data.model.TitleId
import quay.data.model.TitleKind
import quay.data.model.TitleSummary
import quay.data.model.resolvePlayablePivot
import quay.data.sync.ProfileSyncStore
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.home_retry_suggestions
import quay.ui.resources.home_your_library
import quay.ui.resources.home_your_watchlist
import quay.ui.resources.search_trending
import quay.ui.resources.title_continue_watching
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.TitleArtwork
import quay.ui.shared.gutters
import quay.ui.shared.home.HomeLibrary
import quay.ui.shared.home.loadingFirstPage
import quay.ui.shared.pagePadding
import quay.ui.shared.pageSides
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.pageItems
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.titleArtworkUrl
import quay.ui.shared.tv.TvBackToTop
import quay.ui.shared.tv.pageFocusRoom
import quay.ui.shared.tv.tvSnapScroll

/** One Continue watching entry: the title, how far along it is, and the next episode to play for shows. */
data class ContinueWatchingItem(val title: TitleSummary, val progressFraction: Float?, val nextEpisodeHint: String?)

private const val NO_NEXT_PAGE = -1L
private const val TRENDING_SOURCE = "trending/all/week"

/** The personalized Home feed: hero items plus paged rows, as loaded by [rememberHomeFeedState]. */
data class HomeFeedState(
    val heroes: List<HeroItemDTO>,
    val heroesLoading: Boolean,
    val rows: List<HomeRowDTO>,
    val nextPage: Long?,
    val failed: Boolean,
    val loadNextPage: () -> Unit,
)

/** The same row key for the D-pad's focus memory and for paging on every screen. */
fun feedRowKey(row: HomeRowDTO) = "feed:${row.source}|${row.title}"

/** List item key of the loading or retry footer for [page]. */
fun feedPageKey(page: Long) = "feed-page-$page"

/** An empty page can still have a successor, even when there is no shelf to focus yet. */
private suspend fun LazyListState.awaitLastRow(lastRow: String?, page: Long) {
    if (page == 0L || lastRow == null) return
    val footer = feedPageKey(page)
    snapshotFlow { layoutInfo.visibleItemsInfo.any { it.key == lastRow || it.key == footer } }.first { it }
}

/** Home feed pages loaded so far, kept across navigation and configuration changes. */
class HomePages : ViewModel() {
    val heroes = mutableStateOf<List<HeroItemDTO>>(emptyList())
    val rows = mutableStateOf<List<HomeRowDTO>>(emptyList())
    val nextPage = mutableLongStateOf(0L)
    val failed = mutableStateOf(false)
}

/**
 * Loads the Home hero and feed rows. Without a hero from the server, some of [newest] are featured.
 * Load ahead as the last row comes into view. The D-pad cannot move focus to a loading footer.
 */
@Composable
fun rememberHomeFeedState(
    listState: LazyListState,
    newest: List<TitleSummary>,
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

    // Schmäh may supply a translation after the fallback row was fetched.
    val trending = quayString(Res.string.search_trending)
    val effectiveRows = remember(rows, disliked, trending) {
        filterHomeRows(rows, disliked.catalogIds, trending)
    }
    val lastRow = effectiveRows.lastOrNull()?.let(::feedRowKey)
    LaunchedEffect(listState, platform, langTag, nextPage, failed, lastRow) {
        if (failed || nextPage == NO_NEXT_PAGE) return@LaunchedEffect
        listState.awaitLastRow(lastRow, nextPage)
        loadNextPage()
    }

    val effectiveHeroes = remember(heroes, newest, language, disliked) {
        visibleHomeHeroes(heroes, newest, language, disliked)
    }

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

private fun filterHomeRows(
    rows: List<HomeRowDTO>,
    disliked: Set<Pair<String, Int>>,
    trending: String,
): List<HomeRowDTO> = rows.mapNotNull { row ->
    val items = row.items.filterNot { (it.kind.value to it.tmdbId) in disliked }
    val title = if (row.source == TRENDING_SOURCE && row.title.isEmpty()) trending else row.title
    items.takeIf { it.isNotEmpty() }?.let { row.copy(title = title, items = it) }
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
            title = "", // Localized by rememberHomeFeedState.
            style = HomeRowDTO.Style.POSTER,
            source = TRENDING_SOURCE,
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
 * What to go on with, the title watched last first. Shows resume at the next-episode pivot (and drop out once the
 * finale is watched); movies drop out once watched.
 */
internal fun List<StartedTitle>.continueWatching(profileId: ProfileId, language: String): List<ContinueWatchingItem> =
    map { started ->
        val rows = started.progress.filter { it.profileId == profileId }.sortedByDescending { it.updatedAt }
        started to rows
    }.sortedByDescending { (_, rows) -> rows.first().updatedAt }.mapNotNull { (started, rows) ->
        if (started.title.kind == TitleKind.SHOW) {
            started.nextEpisode(rows, language)
        } else {
            val latest = rows.first()
            if (latest.watched || latest.positionSeconds <= 0.0) return@mapNotNull null
            ContinueWatchingItem(started.title, latest.fraction(), null)
        }
    }

private fun StartedTitle.nextEpisode(rows: List<WatchProgress>, language: String): ContinueWatchingItem? {
    val refs = episodes.map { EpisodeRef(it.id.value, it.seasonNumber, it.episodeNumber, it.videoId?.value) }
    val progress = rows.mapNotNull { row ->
        row.episodeId?.let {
            EpisodeProgressRef(it.value, row.watched, row.positionSeconds, row.updatedAt.toString())
        }
    }.associateBy { it.episodeId }
    val pivot = resolvePlayablePivot(refs, progress) ?: return null
    val pivotProgress = rows.firstOrNull { it.episodeId?.value == pivot.episodeId }
    if (pivotProgress?.watched == true) return null
    val episodeName = episodes.firstOrNull { it.id.value == pivot.episodeId }?.name?.resolve(language).orEmpty()
    val code = "S${pivot.seasonNumber} E${pivot.episodeNumber}"
    return ContinueWatchingItem(
        title = title,
        progressFraction = pivotProgress?.fraction(),
        nextEpisodeHint = if (episodeName.isNotBlank()) "$code · $episodeName" else code,
    )
}

private fun WatchProgress.fraction(): Float? = durationSeconds?.takeIf { it > 0.0 }
    ?.let { (positionSeconds / it).toFloat().coerceIn(0f, 1f) }
    ?.takeIf { it > 0f }

/** The episode or movie that Play on a hero item starts, or null when it has nothing playable. */
suspend fun resolveHeroPlayback(store: ProfileSyncStore, hero: HeroItemDTO): PlaybackRequest? {
    val titleId = hero.titleId ?: return null
    val fallbackVideoId = hero.previewVideoId ?: return null
    if (hero.kind != HeroItemDTO.Kind.SHOW) {
        return PlaybackRequest(titleId, null, fallbackVideoId, hero.name, null)
    }
    val episodes = runCatching { store.session.database.read { titles().episodes(TitleId(titleId)) } }
        .getOrDefault(emptyList())
    return resolveShowPlayback(store, titleId, hero.name, episodes)
}

/**
 * The episode of a show that playing it starts: the one the title page's Watch now plays ([resolveNextEpisode]),
 * the next one to watch, resuming one in progress, or the latest once the profile has caught up.
 */
internal suspend fun resolveShowPlayback(
    store: ProfileSyncStore,
    titleId: String,
    name: String,
    episodes: List<ShowEpisode>,
): PlaybackRequest? {
    val progressRows = runCatching {
        store.session.database.read { progress().ofTitle(store.profileId, TitleId(titleId)) }
    }.getOrDefault(emptyList())
    val progress = progressRows.mapNotNull { row -> row.episodeId?.let { it to row } }.toMap()
    val next = resolveNextEpisode(episodes, progress) ?: return null
    val videoId = next.videoId?.value ?: return null
    val subtitle = episodeCode(next.seasonNumber, next.episodeNumber)
    return PlaybackRequest(titleId, next.id.value, videoId, name, subtitle)
}

/** Observes what the profile can go on watching. */
@Composable
fun rememberContinueWatching(store: ProfileSyncStore, language: String): List<ContinueWatchingItem> {
    val items by remember(store, language) {
        store.session.database.watch { titles().started(store.profileId) }
            .map { it.continueWatching(store.profileId, language) }
            .flowOn(IoDispatcher)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    return items
}

/**
 * Observes the library, loaded as it is scrolled, for one list alone. A page under another one stays in use, so two
 * lists on the same titles would load them back and forth without end.
 */
@Composable
fun rememberLibrary(store: ProfileSyncStore): LazyPagingItems<TitleSummary> =
    remember(store) { store.session.database.library() }.collectAsLazyPagingItems()

/** Observes the library titles on the profile's watchlist, loaded as they are scrolled, for one list alone. */
@Composable
fun rememberWatchlist(store: ProfileSyncStore): LazyPagingItems<TitleSummary> =
    remember(store) { store.session.database.watchlist(store.profileId) }
        .collectAsLazyPagingItems()

/** [open], for the cards of [row]; notes that the title was picked there. */
private fun <T> pickedFrom(row: String, open: (T) -> Unit): (T) -> Unit = {
    Usage.picked(row)
    open(it)
}

private data class HomeScreenCallbacks(
    val onOpenSummary: (TitleSummary) -> Unit,
    val onOpenCategory: (title: String, source: String) -> Unit,
    val onOpenCatalogItem: (CatalogItemDTO) -> Unit,
    val onOpenHeroDetails: (HeroItemDTO) -> Unit,
    val onPlayHeroTitle: (HeroItemDTO) -> Unit,
)

@Composable
fun SharedHomeScreen(
    library: HomeLibrary,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onSelectTitle: (String) -> Unit,
    onOpenCategory: (title: String, source: String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenSummary: (TitleSummary) -> Unit = { onSelectTitle(it.id.value) },
) {
    val language = contentLanguage()
    val langTag = tmdbLanguageTag()
    val scope = rememberCoroutineScope()
    // Home's rows, by key: the shelf it was at is found again where more shelves load in above it.
    val itemKeys = remember { PageItemKeys() }
    val listState = rememberPageListState(itemKeys)

    val continueWatching = rememberContinueWatching(store, language)
    val watchlisted = rememberWatchlist(store)
    val feed = rememberHomeFeedState(listState, library.newest, platform, language, langTag, dislikedTitles(store))
    val heroVisible by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex == 0 }
    }

    val callbacks = HomeScreenCallbacks(
        onOpenSummary = onOpenSummary,
        onOpenCategory = onOpenCategory,
        onOpenCatalogItem = { item ->
            scope.launch { importCatalogItem(platform, item)?.let(onSelectTitle) }
        },
        onOpenHeroDetails = { hero ->
            Usage.picked("hero")
            scope.launch { resolveHeroTitleId(platform, hero)?.let(onSelectTitle) }
        },
        onPlayHeroTitle = { hero ->
            Usage.picked("hero")
            scope.launch {
                val request = resolveHeroPlayback(store, hero)
                if (request != null) {
                    Usage.found(request.titleId)
                    platform.play(request)
                } else {
                    resolveHeroTitleId(platform, hero)?.let(onSelectTitle)
                }
            }
        },
    )

    ProvideTitleActions(store, platform, onSelectTitle) {
        HomeScreenBody(
            library = library,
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
    library: HomeLibrary,
    continueWatching: List<ContinueWatchingItem>,
    watchlisted: LazyPagingItems<TitleSummary>,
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
    TvBackToTop(listState)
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
            modifier = Modifier.fillMaxSize().tvSnapScroll(listState, Orientation.Vertical, pageFocusRoom()),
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
                            onSelect = pickedFrom("continue_watching", callbacks.onOpenSummary),
                        )
                    }
                }

                if (watchlisted.itemCount > 0) {
                    item(key = "watchlist") {
                        LibraryShelfRow(
                            title = watchlistTitle,
                            titles = watchlisted,
                            cardWidth = libraryCardWidth,
                            horizontalPadding = pad,
                            language = language,
                            onSelect = pickedFrom("watchlist", callbacks.onOpenSummary),
                            onSeeAll = { callbacks.onOpenCategory(watchlistTitle, LOCAL_WATCHLIST_SOURCE) },
                        )
                    }
                }

                when {
                    library.titles.loadingFirstPage -> item(key = "library-loading") {
                        SkeletonShelf(cardWidth = libraryCardWidth, aspectRatio = 16f / 10f, horizontalPadding = pad)
                    }

                    library.titles.itemCount > 0 -> item(key = "library") {
                        LibraryShelfRow(
                            title = libraryTitle,
                            titles = library.titles,
                            cardWidth = libraryCardWidth,
                            horizontalPadding = pad,
                            language = language,
                            onSelect = pickedFrom("library", callbacks.onOpenSummary),
                            onSeeAll = { callbacks.onOpenCategory(libraryTitle, LOCAL_LIBRARY_SOURCE) },
                        )
                    }
                }

                items(feed.rows, key = ::feedRowKey) { row ->
                    HomeFeedRow(
                        row = row,
                        posterWidth = posterWidth,
                        cardWidth = cardWidth,
                        horizontalPadding = pad,
                        onSelect = pickedFrom(row.source, callbacks.onOpenCatalogItem),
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
    onSelect: (TitleSummary) -> Unit,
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
            newestFirst = true,
            remembersCard = true,
        ) {
            items(items, key = { it.title.id.value }) { entry ->
                ContinueWatchingCard(
                    entry = entry,
                    language = language,
                    onClick = { onSelect(entry.title) },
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
