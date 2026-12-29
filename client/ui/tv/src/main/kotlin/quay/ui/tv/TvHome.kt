package quay.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HeroItemDTO
import quay.api.generated.models.HomeRowDTO
import quay.data.model.TitleId
import quay.data.model.TitleSummary
import quay.data.sync.ProfileSyncStore
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.home_retry_suggestions
import quay.ui.resources.home_your_library
import quay.ui.resources.home_your_watchlist
import quay.ui.resources.title_continue_watching
import quay.ui.resources.tv_loading_library
import quay.ui.resources.tv_loading_suggestions
import quay.ui.shared.home.HomeLibrary
import quay.ui.shared.home.at
import quay.ui.shared.home.loadingFirstPage
import quay.ui.shared.restore.PageItemKeys
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.screens.ContinueWatchingItem
import quay.ui.shared.screens.HomeFeedState
import quay.ui.shared.screens.contentLanguage
import quay.ui.shared.screens.dislikedTitles
import quay.ui.shared.screens.feedPageKey
import quay.ui.shared.screens.feedRowKey
import quay.ui.shared.screens.importCatalogItem
import quay.ui.shared.screens.rememberContinueWatching
import quay.ui.shared.screens.rememberHomeFeedState
import quay.ui.shared.screens.rememberWatchlist
import quay.ui.shared.screens.resolveHeroTitleId
import quay.ui.shared.screens.tmdbLanguageTag
import quay.ui.shared.tmdbArtworkUrl

internal const val HOME_INITIAL_FOCUS = "hero"

private const val HOME_HERO_KEY = "hero"

private val PosterWidth = 124.dp
private val LandscapeWidth = 236.dp

private class HomeCallbacks(
    val openTitle: (String) -> Unit,
    val openCatalogItem: (CatalogItemDTO) -> Unit,
    val openHero: (HeroItemDTO) -> Unit,
    val previewStream: suspend (videoId: String) -> String?,
)

/**
 * The 10-foot Home: a featured hero carousel followed by Continue watching, the watchlist, the library and the
 * personalized feed rows. Back scrolls to the top first and only then leaves the app.
 */
@Composable
internal fun TvHomeScreen(
    library: HomeLibrary,
    session: TvSession,
    focus: TvFocusMemory,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val language = contentLanguage()
    // Scrolled back to where it was in the last run; focus follows to the item that had it.
    // Rows by key: the shelf it was at is found again where more shelves load in above it.
    val itemKeys = remember { PageItemKeys() }
    val listState = rememberPageListState(itemKeys)
    val scope = rememberCoroutineScope()
    val platform = session.platform
    val continueWatching = rememberContinueWatching(session.store, language)
    val watchlisted = rememberWatchlist(session.store)
    val feed = rememberHomeFeedState(
        listState,
        library.newest,
        platform,
        language,
        tmdbLanguageTag(),
        dislikedTitles(session.store),
    )
    val scrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }
    BackHandler(enabled = scrolled) {
        scope.launch { listState.scrollToItem(0) }
        focus.restoreKey = HOME_INITIAL_FOCUS
    }
    val callbacks = HomeCallbacks(
        openTitle = onOpenTitle,
        openCatalogItem = { item -> scope.launch { importCatalogItem(platform, item)?.let(onOpenTitle) } },
        openHero = { hero ->
            Usage.picked("hero")
            scope.launch { resolveHeroTitleId(platform, hero)?.let(onOpenTitle) }
        },
        previewStream = { videoId ->
            runCatching { platform.withApi { it.videos.startPlayback(videoId).body().streamUrl } }.getOrNull()
        },
    )
    TvRowPage(focus, itemKeys, listState, modifier) {
        item(key = HOME_HERO_KEY) {
            TvHomeHeader(
                heroes = feed.heroes,
                loading = feed.heroesLoading,
                focus = focus,
                listState = listState,
                callbacks = callbacks,
            )
        }
        homeRows(library, continueWatching, watchlisted, session.store, language, focus, callbacks)
        feedRows(feed, focus, callbacks)
    }
}

@Composable
private fun TvHomeHeader(
    heroes: List<HeroItemDTO>,
    loading: Boolean,
    focus: TvFocusMemory,
    listState: LazyListState,
    callbacks: HomeCallbacks,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val heroVisible by remember(listState) { derivedStateOf { listState.showsMostOf(HOME_HERO_KEY) } }
    Box(modifier.fillMaxWidth()) {
        if (heroes.isNotEmpty()) {
            TvHeroCarousel(
                items = heroes,
                focus = focus,
                visible = heroVisible,
                onExplore = callbacks.openHero,
                previewStream = callbacks.previewStream,
                onFocus = { scope.launch { listState.animateScrollToItem(0) } },
            )
        } else {
            Spacer(Modifier.height(if (loading) TV_HERO_HEIGHT else TvSafeVertical))
        }
    }
}

/**
 * Whether at least half of the item with [key] shows in the viewport. The lazy list can keep an item composed after
 * it scrolls out of view, so composition alone doesn't say it's on screen.
 */
private fun LazyListState.showsMostOf(key: Any): Boolean {
    val layout = layoutInfo
    val item = layout.visibleItemsInfo.firstOrNull { it.key == key } ?: return false
    if (item.size <= 0) return false
    val shown =
        minOf(item.offset + item.size, layout.viewportEndOffset) - maxOf(item.offset, layout.viewportStartOffset)
    return shown * 2 >= item.size
}

private fun LazyListScope.homeRows(
    library: HomeLibrary,
    continueWatching: List<ContinueWatchingItem>,
    watchlisted: LazyPagingItems<TitleSummary>,
    store: ProfileSyncStore,
    language: String,
    focus: TvFocusMemory,
    callbacks: HomeCallbacks,
) {
    if (continueWatching.isNotEmpty()) {
        item(key = "continue") {
            TvShelf(
                title = quayString(Res.string.title_continue_watching),
                focus = focus,
                focusKeys = continueWatching.map { "continue:${it.title.id.value}" },
            ) {
                items(continueWatching.size, key = { continueWatching[it].title.id.value }) { index ->
                    val item = continueWatching[index]
                    val title = item.title
                    TvArtworkCard(
                        imageUrl = tmdbArtworkUrl(title.backdrop, "w780")
                            ?: tmdbArtworkUrl(title.poster.resolve(language), "w780"),
                        title = title.name.resolve(language, title.originalTitle),
                        subtitle = item.nextEpisodeHint,
                        progress = item.progressFraction,
                        width = LandscapeWidth,
                        aspectRatio = 16f / 9f,
                        onClick = {
                            Usage.picked("continue_watching")
                            callbacks.openTitle(title.id.value)
                        },
                        modifier = Modifier.restorableFocus(focus, "continue:${title.id.value}"),
                    )
                }
            }
        }
    }
    val database = store.session.database
    librarySection("watchlist", Res.string.home_your_watchlist, watchlisted, language, focus, callbacks) {
        database.read { titles().placeInWatchlist(store.profileId, it) }
    }
    if (library.titles.loadingFirstPage) {
        item(key = "library-loading") { TvRowMessage(quayString(Res.string.tv_loading_library)) }
    } else {
        librarySection("library", Res.string.home_your_library, library.titles, language, focus, callbacks) {
            database.read { titles().placeInLibrary(it) }
        }
    }
}

/** A row of library titles; [placeOf] says where in it one is, for the one that takes focus again. */
private fun LazyListScope.librarySection(
    key: String,
    title: StringResource,
    titles: LazyPagingItems<TitleSummary>,
    language: String,
    focus: TvFocusMemory,
    callbacks: HomeCallbacks,
    placeOf: suspend (TitleId) -> Int?,
) {
    if (titles.itemCount == 0) return
    item(key = key) {
        val row = rememberLazyListState()
        val prefix = "$key:"
        ScrollToRestoredFocus(focus, row, titles) { focused ->
            if (focused.startsWith(prefix)) placeOf(TitleId(focused.removePrefix(prefix))) else null
        }
        TvShelf(quayString(title), state = row, restoreFocus = false) {
            items(titles.itemCount, key = titles.itemKey { it.id.value }) { index ->
                val summary = titles.at(index)
                if (summary == null) {
                    TvArtworkPlace(PosterWidth, aspectRatio = 2f / 3f)
                } else {
                    TvArtworkCard(
                        imageUrl = tmdbArtworkUrl(summary.poster.resolve(language), "w342")
                            ?: tmdbArtworkUrl(summary.backdrop, "w342"),
                        title = summary.name.resolve(language, summary.originalTitle),
                        subtitle = summary.year?.toString(),
                        width = PosterWidth,
                        aspectRatio = 2f / 3f,
                        onClick = {
                            Usage.picked(key)
                            callbacks.openTitle(summary.id.value)
                        },
                        modifier = Modifier.restorableFocus(focus, prefix + summary.id.value),
                    )
                }
            }
        }
    }
}

private fun LazyListScope.feedRows(feed: HomeFeedState, focus: TvFocusMemory, callbacks: HomeCallbacks) {
    items(feed.rows, key = ::feedRowKey) { row ->
        val rowKey = feedRowKey(row)
        TvShelf(
            title = row.title,
            restoreFocus = false,
            focus = focus,
            focusKeys = row.items.map { "$rowKey:${it.kind.value}:${it.tmdbId}" },
        ) {
            itemsIndexed(row.items, key = { _, item -> "${item.kind.value}:${item.tmdbId}" }) { rank, item ->
                TvCatalogCard(row.style, rank, item, focus, rowKey, onOpen = {
                    Usage.picked(row.source)
                    callbacks.openCatalogItem(it)
                })
            }
        }
    }
    val page = feed.nextPage ?: return
    item(key = feedPageKey(page)) {
        if (feed.failed) {
            Box(Modifier.fillMaxWidth().padding(horizontal = TvSafeHorizontal)) {
                TvButton(
                    onClick = feed.loadNextPage,
                    modifier = Modifier.restorableFocus(focus, "feed-retry"),
                ) { Text(quayString(Res.string.home_retry_suggestions)) }
            }
        } else {
            TvRowMessage(quayString(Res.string.tv_loading_suggestions))
        }
    }
}

@Composable
private fun TvCatalogCard(
    style: HomeRowDTO.Style,
    rank: Int,
    item: CatalogItemDTO,
    focus: TvFocusMemory,
    rowKey: String,
    onOpen: (CatalogItemDTO) -> Unit,
    modifier: Modifier = Modifier,
) {
    val landscape = style == HomeRowDTO.Style.LANDSCAPE || style == HomeRowDTO.Style.SPOTLIGHT
    val name = if (style == HomeRowDTO.Style.TOP10) "${rank + 1}. ${item.name}" else item.name
    TvArtworkCard(
        imageUrl = if (landscape) {
            tmdbArtworkUrl(item.backdrop, "w780") ?: tmdbArtworkUrl(item.poster, "w780")
        } else {
            tmdbArtworkUrl(item.poster, "w342") ?: tmdbArtworkUrl(item.backdrop, "w342")
        },
        title = name,
        subtitle = item.year?.toString(),
        width = if (landscape) LandscapeWidth else PosterWidth,
        aspectRatio = if (landscape) 16f / 9f else 2f / 3f,
        onClick = { onOpen(item) },
        modifier = modifier.restorableFocus(focus, "$rowKey:${item.kind.value}:${item.tmdbId}"),
    )
}

@Composable
internal fun TvRowMessage(text: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(horizontal = TvSafeHorizontal, vertical = 16.dp)) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
