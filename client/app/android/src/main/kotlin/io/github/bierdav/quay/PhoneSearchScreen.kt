package io.github.bierdav.quay

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import quay.api.generated.models.CatalogItemDTO
import quay.api.generated.models.ImportTMDBInputBody
import quay.ui.shared.tmdbArtworkUrl

@Composable
internal fun PhoneSearchScreen(phoneAuth: PhoneAuth, onOpenTitle: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var items by remember { mutableStateOf<List<CatalogItemDTO>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) delay(280)
        loading = true
        items = runCatching {
            phoneAuth.withSignedInApi { api ->
                if (trimmed.isEmpty()) {
                    api.catalog.listTrendingCatalog().body().items
                } else {
                    api.catalog.searchCatalog(q = trimmed).body().items
                }
            }
        }.getOrDefault(emptyList())
        loading = false
    }

    Column(
        modifier = Modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            placeholder = { Text("Search movies and shows") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear")
                    }
                }
            },
        )
        Text(
            text = if (query.isBlank()) "Trending now" else "Results",
            style = MaterialTheme.typography.titleMedium,
        )
        if (loading || opening) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(116.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(items, key = { "${it.kind}-${it.tmdbId}" }) { item ->
                    CatalogPosterCard(
                        item = item,
                        onClick = {
                            if (opening) return@CatalogPosterCard
                            opening = true
                            scope.launch {
                                val titleId = runCatching {
                                    phoneAuth.withSignedInApi { api ->
                                        val kind = if (item.kind == CatalogItemDTO.Kind.SHOW) {
                                            ImportTMDBInputBody.Kind.SHOW
                                        } else {
                                            ImportTMDBInputBody.Kind.MOVIE
                                        }
                                        api.catalog.importTMDBTitle(ImportTMDBInputBody(kind, item.tmdbId))
                                            .body().titleId
                                    }
                                }.getOrNull()
                                opening = false
                                if (titleId != null) onOpenTitle(titleId)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CatalogRecommendationRow(title: String, items: List<CatalogItemDTO>, onSelect: (CatalogItemDTO) -> Unit) {
    if (items.isEmpty()) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(items, key = { "${it.kind}-${it.tmdbId}" }) { item ->
                CatalogPosterCard(
                    item = item,
                    modifier = Modifier.width(128.dp),
                    onClick = { onSelect(item) },
                )
            }
        }
    }
}

@Composable
internal fun CatalogPosterCard(item: CatalogItemDTO, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier.clip(shape).clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AsyncImage(
            model = tmdbArtworkUrl(item.poster, "w342") ?: tmdbArtworkUrl(item.backdrop, "w500"),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .border(1.dp, Color.White.copy(alpha = 0.14f), shape),
        )
        Text(
            text = item.name,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
        item.year?.let { year ->
            Text(
                text = year.toString(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}
