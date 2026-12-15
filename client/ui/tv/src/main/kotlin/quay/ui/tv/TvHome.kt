package quay.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.HeroItemDTO
import quay.api.generated.models.HomeRowDTO
import quay.data.model.TitleSummary
import quay.ui.shared.home.HomeUiState
import quay.ui.shared.screens.ContinueWatchingItem
import quay.ui.shared.screens.HomeFeedState
import quay.ui.shared.screens.contentLanguage
import quay.ui.shared.screens.dislikedTitles
import quay.ui.shared.screens.feedPageKey
import quay.ui.shared.screens.importCatalogItem
import quay.ui.shared.screens.rememberContinueWatching
import quay.ui.shared.screens.rememberHomeFeedState
import quay.ui.shared.screens.rememberWatchlisted
import quay.ui.shared.screens.resolveHeroPlayback
import quay.ui.shared.screens.resolveHeroTitleId
import quay.ui.shared.screens.tmdbLanguageTag
import quay.ui.shared.tmdbArtworkUrl

internal const val HOME_INITIAL_FOCUS = "hero"

private val PosterWidth = 124.dp
private val LandscapeWidth = 236.dp

private class HomeCallbacks(
    val openTitle: (String) -> Unit,
    val openCatalogItem: (CatalogItemDTO) -> Unit,
    val openHero: (HeroItemDTO) -> Unit,
    val playHero: (HeroItemDTO) -> Unit,
)

/**
 * The 10-foot Home: a featured hero carousel followed by Continue watching, the watchlist, the library and the
 * personalized feed rows. Back scrolls to the top first and only then leaves the app.
 */
@Composable
internal fun TvHomeScreen(
    homeState: HomeUiState,
    session: TvSession,
    focus: TvFocusMemory,
    onOpenTitle: (String) -> Unit,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val language = contentLanguage()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val platform = session.platform
    val continueWatching = rememberContinueWatching(session.store, homeState.titles, language)
    val watchlisted = rememberWatchlisted(session.store, homeState.titles)
    val feed = rememberHomeFeedState(
        listState,
        homeState.titles,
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
        openHero = { hero -> scope.launch { resolveHeroTitleId(platform, hero)?.let(onOpenTitle) } },
        playHero = { hero ->
            scope.launch {
                val request = resolveHeroPlayback(session.store, hero)
                if (request != null) {
                    platform.play(request)
                } else {
                    resolveHeroTitleId(platform, hero)?.let(onOpenTitle)
                }
            }
        },
    )
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = TvSafeVertical),
    ) {
        item(key = "hero") {
            TvHomeHeader(
                heroes = feed.heroes,
                loading = feed.heroesLoading,
                profileName = session.name,
                focus = focus,
                listState = listState,
                callbacks = callbacks,
                onSignOut = onSignOut,
            )
        }
        homeRows(homeState, continueWatching, watchlisted, language, focus, callbacks)
        feedRows(feed, focus, callbacks)
    }
}

@Composable
private fun TvHomeHeader(
    heroes: List<HeroItemDTO>,
    loading: Boolean,
    profileName: String,
    focus: TvFocusMemory,
    listState: LazyListState,
    callbacks: HomeCallbacks,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    Box(modifier.fillMaxWidth()) {
        if (heroes.isNotEmpty()) {
            TvHeroCarousel(
                items = heroes,
                focus = focus,
                onPlay = callbacks.playHero,
                onDetails = callbacks.openHero,
                onFocus = { scope.launch { listState.animateScrollToItem(0) } },
            )
        } else {
            Spacer(Modifier.height(if (loading) TV_HERO_HEIGHT else 96.dp))
        }
        TvTopBar(
            profileName = profileName,
            focus = focus,
            // Without a hero the sign-out button is the only thing to focus until rows load.
            initialFocus = heroes.isEmpty() && !loading,
            onSignOut = onSignOut,
        )
    }
}

@Composable
private fun TvTopBar(
    profileName: String,
    focus: TvFocusMemory,
    initialFocus: Boolean,
    onSignOut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = TvSafeHorizontal, vertical = TvSafeVertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Quay", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.weight(1f))
        Text(
            profileName,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val buttonFocus = if (initialFocus) {
            Modifier.restorableFocus(focus, HOME_INITIAL_FOCUS)
        } else {
            Modifier.restorableFocus(focus, "sign-out")
        }
        Button(onClick = onSignOut, modifier = buttonFocus) { Text("Sign out") }
    }
}

private fun LazyListScope.homeRows(
    homeState: HomeUiState,
    continueWatching: List<ContinueWatchingItem>,
    watchlisted: List<TitleSummary>,
    language: String,
    focus: TvFocusMemory,
    callbacks: HomeCallbacks,
) {
    if (continueWatching.isNotEmpty()) {
        item(key = "continue") {
            TvShelf("Continue watching") {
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
                        onClick = { callbacks.openTitle(title.id.value) },
                        modifier = Modifier.restorableFocus(focus, "continue:${title.id.value}"),
                    )
                }
            }
        }
    }
    librarySection("watchlist", "Your watchlist", watchlisted, language, focus, callbacks)
    if (homeState.isLoading) {
        item(key = "library-loading") { TvRowMessage("Loading your library…") }
    } else {
        librarySection("library", "Your library", homeState.titles, language, focus, callbacks)
    }
}

private fun LazyListScope.librarySection(
    key: String,
    title: String,
    titles: List<TitleSummary>,
    language: String,
    focus: TvFocusMemory,
    callbacks: HomeCallbacks,
) {
    if (titles.isEmpty()) return
    item(key = key) {
        TvShelf(title) {
            items(titles.size, key = { titles[it].id.value }) { index ->
                val summary = titles[index]
                TvArtworkCard(
                    imageUrl = tmdbArtworkUrl(summary.poster.resolve(language), "w342")
                        ?: tmdbArtworkUrl(summary.backdrop, "w342"),
                    title = summary.name.resolve(language, summary.originalTitle),
                    subtitle = summary.year?.toString(),
                    width = PosterWidth,
                    aspectRatio = 2f / 3f,
                    onClick = { callbacks.openTitle(summary.id.value) },
                    modifier = Modifier.restorableFocus(focus, "$key:${summary.id.value}"),
                )
            }
        }
    }
}

private fun LazyListScope.feedRows(feed: HomeFeedState, focus: TvFocusMemory, callbacks: HomeCallbacks) {
    items(feed.rows.size, key = { "feed:${feed.rows[it].source}|${feed.rows[it].title}" }) { index ->
        val row = feed.rows[index]
        val rowKey = "feed:${row.source}|${row.title}"
        TvShelf(row.title) {
            itemsIndexed(row.items, key = { _, item -> "${item.kind.value}:${item.tmdbId}" }) { rank, item ->
                TvCatalogCard(row.style, rank, item, focus, rowKey, callbacks.openCatalogItem)
            }
        }
    }
    val page = feed.nextPage ?: return
    item(key = feedPageKey(page)) {
        if (feed.failed) {
            Box(Modifier.fillMaxWidth().padding(horizontal = TvSafeHorizontal)) {
                Button(
                    onClick = feed.loadNextPage,
                    modifier = Modifier.restorableFocus(focus, "feed-retry"),
                ) { Text("Retry suggestions") }
            }
        } else {
            TvRowMessage("Loading suggestions…")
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
