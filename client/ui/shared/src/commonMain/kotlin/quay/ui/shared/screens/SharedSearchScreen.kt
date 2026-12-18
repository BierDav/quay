package quay.ui.shared.screens

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.search_clear
import quay.ui.resources.search_no_matches
import quay.ui.resources.search_placeholder
import quay.ui.resources.search_results
import quay.ui.resources.search_trending
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.pagePadding
import quay.ui.shared.tv.tvSnapScroll

/**
 * Search with trending titles before the first keystroke. A positive [focusRequest] focuses the field whenever it
 * changes. [resultModifier] decorates each result card, keyed by `kind-tmdbId`, e.g. so a TV can return focus to the
 * result it opened.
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
) {
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val searchFocus = rememberSearchFocus(focusRequest, onSearchFocus)

    val lang = tmdbLanguageTag()

    LaunchedEffect(query, lang) {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) delay(280)
        loading = true
        results = runCatching {
            platform.withApi { api ->
                if (trimmed.isEmpty()) {
                    api.catalog.listTrendingCatalog(lang = lang).body().items
                } else {
                    api.catalog.searchCatalog(q = trimmed, lang = lang).body().items
                }
            }
        }.getOrDefault(emptyList())
        loading = false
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
                    onValueChange = { query = it },
                    modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().focusRequester(searchFocus),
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
                        val gridState = rememberLazyGridState()
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minPosterWidth),
                            state = gridState,
                            modifier = Modifier.tvSnapScroll(gridState, Orientation.Vertical),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            items(results, key = ::searchResultKey) { item ->
                                CatalogPosterCard(
                                    item = item,
                                    modifier = resultModifier(searchResultKey(item)),
                                    onClick = {
                                        if (!opening) {
                                            opening = true
                                            scope.launch {
                                                val titleId = importCatalogItem(platform, item)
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

private fun searchResultKey(item: CatalogItemDTO): String = "${item.kind}-${item.tmdbId}"

@Composable
private fun rememberSearchFocus(focusRequest: Int, onSearchFocus: () -> Unit): FocusRequester {
    val requester = remember { FocusRequester() }
    val onFocus by rememberUpdatedState(onSearchFocus)
    LaunchedEffect(focusRequest) {
        if (focusRequest != 0 && requester.requestFocus()) onFocus()
    }
    return requester
}
