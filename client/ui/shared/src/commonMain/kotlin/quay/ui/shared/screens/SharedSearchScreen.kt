package quay.ui.shared.screens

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
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.ui.shared.QuayPlatformBridge

@Suppress("CyclomaticComplexMethod")
@Composable
fun SharedSearchScreen(platform: QuayPlatformBridge, onOpenTitle: (String) -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isNotEmpty()) delay(250)
        loading = true
        results = runCatching {
            platform.withApi { api ->
                if (q.isEmpty()) {
                    api.catalog.listTrendingCatalog().body().items
                } else {
                    api.catalog.searchCatalog(q).body().items
                }
            }
        }.getOrDefault(emptyList())
        loading = false
    }

    fun select(item: CatalogItemDTO) {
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
            if (imported != null) onOpenTitle(imported.titleId)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val horizontalPad = if (maxWidth >= 840.dp) 28.dp else 16.dp
        val cols = when {
            maxWidth >= 1100.dp -> 6
            maxWidth >= 840.dp -> 5
            maxWidth >= 600.dp -> 4
            else -> 3
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = horizontalPad, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search movies & shows…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Clear")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = if (query.isBlank()) "Trending now" else "Results",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            if (loading && results.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(results.chunked(cols), key = { row ->
                        row.joinToString("-") { "${it.kind}-${it.tmdbId}" }
                    }) { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            row.forEach { item ->
                                CatalogPosterCard(
                                    item = item,
                                    modifier = Modifier.weight(1f),
                                    onClick = { select(item) },
                                )
                            }
                            repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    item { Spacer(Modifier.height(12.dp)) }
                }
            }
        }
    }
}
