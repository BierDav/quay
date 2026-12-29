package quay.ui.shared.screens

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.compose.LazyPagingItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.data.model.TitleSummary
import quay.data.sync.ProfileSyncStore
import quay.telemetry.Usage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.action_back
import quay.ui.resources.category_empty
import quay.ui.resources.category_library_empty
import quay.ui.resources.category_retry
import quay.ui.resources.category_watchlist_empty
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.home.at
import quay.ui.shared.home.loadingFirstPage
import quay.ui.shared.pagePadding
import quay.ui.shared.restore.rememberPageListState
import quay.ui.shared.tv.TvRingFrame
import quay.ui.shared.tv.tvRememberFocus
import quay.ui.shared.tv.tvRingAround
import quay.ui.shared.tv.tvRingFrame
import quay.ui.shared.tv.tvRow
import quay.ui.shared.tv.tvSnapScroll

/**
 * Full-list grid screen opened from any Home category arrow button. Displays either a local library/watchlist
 * collection or an endlessly paginated server catalog source (`/v1/catalog/list`).
 */
@Composable
fun SharedCategoryScreen(
    title: String,
    source: String,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSummary: (TitleSummary) -> Unit = { onOpenTitle(it.id.value) },
) {
    val picked = { Usage.picked(source) }
    val isLocal = source == LOCAL_LIBRARY_SOURCE || source == LOCAL_WATCHLIST_SOURCE
    ProvideTitleActions(store, platform, onOpenTitle) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(pagePadding()),
        ) {
            PageTopBar(title, onBack, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp))
            if (isLocal) {
                LocalCategoryGrid(
                    source = source,
                    titles = if (source == LOCAL_WATCHLIST_SOURCE) rememberWatchlist(store) else rememberLibrary(store),
                    onOpen = {
                        picked()
                        onOpenSummary(it)
                    },
                    modifier = Modifier.weight(1f),
                )
            } else {
                RemoteCategoryGrid(
                    source = source,
                    store = store,
                    platform = platform,
                    onOpenTitle = {
                        picked()
                        onOpenTitle(it)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun PageTopBar(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val ring = remember { TvRingFrame() }
        Surface(
            modifier = Modifier.tvRingFrame(ring),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = CircleShape,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.tvRememberFocus().tvRingAround(ring)) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = quayString(Res.string.action_back))
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun LocalCategoryGrid(
    source: String,
    titles: LazyPagingItems<TitleSummary>,
    onOpen: (TitleSummary) -> Unit,
    modifier: Modifier = Modifier,
) {
    val language = contentLanguage()

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val pad = adaptiveHorizontalPadding(maxWidth)
        val columns = adaptiveColumns(maxWidth, compact = 2)
        if (titles.itemCount == 0) {
            if (titles.loadingFirstPage) return@BoxWithConstraints
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = quayString(
                        if (source == LOCAL_WATCHLIST_SOURCE) {
                            Res.string.category_watchlist_empty
                        } else {
                            Res.string.category_library_empty
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            val gridState = rememberPageListState()
            LazyColumn(
                state = gridState,
                modifier = Modifier.fillMaxSize().tvSnapScroll(gridState, Orientation.Vertical),
                contentPadding = PaddingValues(horizontal = pad, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val row = { index: Int -> index * columns until minOf((index + 1) * columns, titles.itemCount) }
                items(
                    count = (titles.itemCount + columns - 1) / columns,
                    // By its titles, so the page finds the row again; by place while they load.
                    key = { index -> row(index).joinToString("-") { titles.peek(it)?.id?.value ?: "#$it" } },
                ) { index ->
                    Row(Modifier.fillMaxWidth().tvRow(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (place in row(index)) {
                            LibraryThumbnailCard(
                                title = titles.at(place),
                                language = language,
                                onSelect = onOpen,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - row(index).count()) { Spacer(Modifier.weight(1f)) }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

private data class RemoteCategoryState(
    val items: List<CatalogItemDTO>,
    val nextPage: Int?,
    val loading: Boolean,
    val failed: Boolean,
    val loadMore: () -> Unit,
)

private fun categoryPageKey(page: Int) = "category-page-$page"

private class CategoryPages : ViewModel() {
    val items = mutableStateOf<List<CatalogItemDTO>>(emptyList())
    val nextPage = mutableIntStateOf(1)
    val failed = mutableStateOf(false)
}

@Composable
private fun rememberRemoteCategoryState(
    listState: LazyListState,
    source: String,
    lang: String,
    platform: QuayPlatformBridge,
    pages: CategoryPages = viewModel(key = "$source/$lang") { CategoryPages() },
): RemoteCategoryState {
    val scope = rememberCoroutineScope()
    var items by pages.items
    var nextPage by pages.nextPage
    var loading by remember(source, lang, platform) { mutableStateOf(false) }
    var failed by pages.failed

    suspend fun loadNextPage() {
        val page = nextPage
        if (page == 0 || loading) return
        loading = true
        try {
            val result = platform.withApi {
                it.catalog.listCatalogSource(source = source, page = page, lang = lang).body()
            }
            val existing = items.map { it.kind to it.tmdbId }.toHashSet()
            items = items + result.items.filter { existing.add(it.kind to it.tmdbId) }
            nextPage = (result.page + 1).takeIf { it > page && it <= result.totalPages } ?: 0
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }

    LaunchedEffect(listState, source, lang, platform, nextPage, failed) {
        val page = nextPage
        if (page == 0 || failed) return@LaunchedEffect
        if (page != 1) {
            val key = categoryPageKey(page)
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.key == key } }.first { it }
        }
        loadNextPage()
    }

    return RemoteCategoryState(
        items = items,
        nextPage = nextPage.takeIf { it != 0 },
        loading = loading,
        failed = failed,
        loadMore = { scope.launch { loadNextPage() } },
    )
}

@Composable
private fun RemoteCategoryGrid(
    source: String,
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lang = tmdbLanguageTag()
    val scope = rememberCoroutineScope()
    val listState = rememberPageListState()
    val state = rememberRemoteCategoryState(listState, source, lang, platform)
    val disliked = dislikedTitles(store).catalogIds
    val visible = remember(state.items, disliked) {
        state.items.filterNot { (it.kind.value to it.tmdbId) in disliked }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val pad = adaptiveHorizontalPadding(maxWidth)
        val columns = adaptiveColumns(maxWidth, compact = 3)
        val rows = remember(visible, columns) { visible.chunked(columns) }
        if (visible.isEmpty() && state.nextPage == null) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(quayString(Res.string.category_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().tvSnapScroll(listState, Orientation.Vertical),
                contentPadding = PaddingValues(horizontal = pad, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(rows, key = { row -> row.joinToString("-") { "${it.kind}-${it.tmdbId}" } }) { row ->
                    Row(Modifier.fillMaxWidth().tvRow(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (entry in row) {
                            CatalogPosterCard(
                                item = entry,
                                onClick = { scope.launch { importCatalogItem(platform, entry)?.let(onOpenTitle) } },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                state.nextPage?.let { page ->
                    item(key = categoryPageKey(page)) {
                        PaginationFooter(
                            state.loading,
                            state.failed,
                            quayString(Res.string.category_retry),
                            state.loadMore,
                        )
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }
}

@Composable
internal fun PaginationFooter(loading: Boolean, failed: Boolean, retryLabel: String, onRetry: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(64.dp), contentAlignment = Alignment.Center) {
        when {
            loading -> CircularProgressIndicator()
            failed -> TextButton(onClick = onRetry) { Text(retryLabel) }
        }
    }
}
