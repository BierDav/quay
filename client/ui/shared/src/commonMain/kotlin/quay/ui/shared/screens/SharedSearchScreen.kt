package quay.ui.shared.screens

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.data.model.TitleKind
import quay.data.sync.ProfileSyncStore
import quay.telemetry.Usage
import quay.telemetry.UsageSession
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.search_clear
import quay.ui.resources.search_no_matches
import quay.ui.resources.search_placeholder
import quay.ui.resources.search_results
import quay.ui.resources.search_trending
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.pagePadding
import quay.ui.shared.restore.rememberPageGridState
import quay.ui.shared.restore.rememberPageQuery
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.tvSnapScroll
import quay.ui.shared.tv.tvTextField

/** How long the results have to stand before the search counts. */
private const val SEARCH_SETTLED_MS = 2_000L

/**
 * Search with trending titles before the first keystroke. A positive [focusRequest] focuses the field whenever it
 * changes. [resultModifier] decorates each result card, keyed by `kind-tmdbId`, e.g. so a TV can return focus to the
 * result it opened. [store] gives the cards their menu; [library] is searched while the server can't be reached.
 */
@Composable
fun SharedSearchScreen(
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
    focusRequest: Int = 0,
    onSearchFocus: () -> Unit = {},
    resultModifier: @Composable (key: String) -> Modifier = { Modifier },
    store: ProfileSyncStore? = null,
    library: ProfileSyncStore? = store,
) {
    var query by rememberPageQuery()
    var results by remember { mutableStateOf<List<SearchResult>>(emptyList()) }
    val usage = remember { SearchUsage() }
    var loading by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val searchFocus = rememberSearchFocus(focusRequest, onSearchFocus)
    val gridState = rememberPageGridState()
    KeyboardFollowsScroll(gridState, searchFocus)

    val lang = tmdbLanguageTag()
    val contentLanguage = contentLanguage()

    LaunchedEffect(query, lang, library, contentLanguage) {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) delay(280)
        loading = true
        results = platform.search(trimmed, lang, library, contentLanguage)
        loading = false
        // New results start from their top, as a fresh list would.
        gridState.requestScrollToItem(0)
        usage.answered(trimmed, results.size)
    }

    ProvideTitleActions(store, platform, onOpenTitle) {
        BoxWithConstraints(
            modifier = modifier.fillMaxSize()
                .padding(pagePadding()),
        ) {
            val minPosterWidth = if (maxWidth >= 840.dp) 152.dp else 116.dp
            Column(
                modifier = Modifier.fillMaxSize().padding(
                    horizontal = adaptiveHorizontalPadding(maxWidth),
                    vertical = 12.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        usage.typed(it)
                        query = it
                    },
                    modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().focusRequester(searchFocus).tvTextField(),
                    singleLine = true,
                    shape = RoundedCornerShape(28.dp),
                    placeholder = { Text(quayString(Res.string.search_placeholder)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = quayString(Res.string.search_clear))
                            }
                        }
                    },
                )
                Text(
                    text = quayString(if (query.isBlank()) Res.string.search_trending else Res.string.search_results),
                    style = MaterialTheme.typography.titleMedium,
                )
                when {
                    loading || opening -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }

                    results.isEmpty() && query.isNotBlank() -> Text(
                        text = quayString(Res.string.search_no_matches, query.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minPosterWidth),
                            state = gridState,
                            modifier = Modifier.tvSnapScroll(gridState, Orientation.Vertical),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            items(results, key = SearchResult::key) { result ->
                                CatalogPosterCard(
                                    item = result.item,
                                    modifier = resultModifier(result.key),
                                    onClick = {
                                        if (!opening) {
                                            opening = true
                                            scope.launch {
                                                val titleId = usage.open {
                                                    result.titleId ?: importCatalogItem(platform, result.item)
                                                }
                                                opening = false
                                                if (titleId != null) onOpenTitle(titleId)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The search on the page, as it is reported. */
internal class SearchUsage {
    private var typed: Pair<String, UsageSession?>? = null
    private var shown = Shown("", 0, null)

    /** Someone typed [text]. A query that came back with the page is no search. */
    fun typed(text: String) {
        typed = text.trim() to Usage.session.value
    }

    /** The page shows the [results] for [query]; cancelled when it changes. */
    suspend fun answered(query: String, results: Int) {
        // Someone may type on before this is cancelled; what they type then says nothing about [query].
        shown = Shown(query, results, typed?.takeIf { (text, _) -> text == query }?.second)
        // Once they stopped typing: "bre" on the way to "breaking bad" is no search.
        delay(SEARCH_SETTLED_MS)
        shown.searched()
    }

    /** One of the results was picked, so it was a search however short they stood; [resolve] says which title it is. */
    suspend fun open(resolve: suspend () -> String?): String? {
        val from = shown
        from.searched()
        return resolve()?.also { from.picked() }
    }

    /** Results and what for, which someone typed in [session]; only there may the query be reported. */
    private class Shown(val query: String, val results: Int, val session: UsageSession?) {
        private fun known() = session != null && session === Usage.session.value

        fun searched() {
            if (known()) Usage.searched(query, results)
        }

        fun picked() = Usage.picked(
            if (query.isEmpty()) "trending" else "results",
            query.takeIf { it.isNotEmpty() && known() },
        )
    }
}

private suspend fun QuayPlatformBridge.search(
    query: String,
    lang: String,
    library: ProfileSyncStore?,
    contentLanguage: String,
): List<SearchResult> = runCatching {
    withApi { api ->
        if (query.isEmpty()) {
            api.catalog.listTrendingCatalog(lang = lang).body().items
        } else {
            api.catalog.searchCatalog(q = query, lang = lang).body().items
        }.map { SearchResult(it) }
    }
}.getOrElse { failure ->
    if (failure is CancellationException) throw failure
    library?.searchLibrary(query, contentLanguage).orEmpty()
}

/** What a search found: in TMDB's catalog, or as [titleId] in the library. */
private class SearchResult(val item: CatalogItemDTO, val titleId: String? = null) {
    val key: String get() = "${item.kind}-${item.tmdbId}"
}

/** Searches the titles on this device, for while the server can't be reached. */
private suspend fun ProfileSyncStore.searchLibrary(query: String, language: String): List<SearchResult> =
    session.database.searchTitles(query, limit = 60).map { (title, tmdbId) ->
        val item = CatalogItemDTO(
            kind = if (title.kind == TitleKind.SHOW) CatalogItemDTO.Kind.SHOW else CatalogItemDTO.Kind.MOVIE,
            name = title.name.resolve(language, title.originalTitle),
            originalTitle = title.originalTitle,
            overview = "",
            tmdbId = tmdbId,
            voteAverage = 0.0,
            backdrop = title.backdrop,
            poster = title.poster.resolve(language),
            year = title.year,
        )
        SearchResult(item, title.id.value)
    }

/**
 * While the on-screen keyboard is up for the search field ([field]), scrolling the results away from their top puts
 * it away, to show more of them; scrolling back to the top brings it back with the field focused, so typing carries
 * on. A keyboard the user put away themselves stays away. A TV's remote moves through the results with focus, and a
 * hardware keyboard has nothing to put away, so neither changes.
 */
@Composable
private fun KeyboardFollowsScroll(grid: LazyGridState, field: FocusRequester) {
    if (LocalTvMode.current) return
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val imeVisible by rememberUpdatedState(WindowInsets.ime.getBottom(LocalDensity.current) > 0)
    var putAway by remember { mutableStateOf(false) }
    LaunchedEffect(grid) {
        snapshotFlow { grid.firstVisibleItemIndex == 0 && grid.firstVisibleItemScrollOffset == 0 }
            .distinctUntilChanged()
            .collect { atTop ->
                when {
                    !atTop && imeVisible && grid.isScrollInProgress -> {
                        putAway = true
                        keyboard?.hide()
                        focus.clearFocus()
                    }

                    // Only the user's own scroll back up: the grid growing as the keyboard goes can land it at the
                    // top too, which is no scroll back.
                    atTop && putAway && grid.isScrollInProgress && grid.lastScrolledBackward -> {
                        putAway = false
                        if (runCatching { field.requestFocus() }.isSuccess) keyboard?.show()
                    }
                }
            }
    }
}

@Composable
private fun rememberSearchFocus(focusRequest: Int, onSearchFocus: () -> Unit): FocusRequester {
    val requester = remember { FocusRequester() }
    val onFocus by rememberUpdatedState(onSearchFocus)
    LaunchedEffect(focusRequest) {
        if (focusRequest != 0 && requester.requestFocus()) onFocus()
    }
    return requester
}
