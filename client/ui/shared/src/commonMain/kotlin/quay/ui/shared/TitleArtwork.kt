package quay.ui.shared

import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import quay.data.model.TitleSummary

fun tmdbArtworkUrl(path: String?, size: String): String? {
    val file = path?.takeIf { it.startsWith('/') && it.length > 1 } ?: return null
    return "https://image.tmdb.org/t/p/$size$file"
}

@Composable
fun TitleArtwork(title: TitleSummary, modifier: Modifier = Modifier) {
    AsyncImage(
        model = tmdbArtworkUrl(title.backdrop, "w780") ?: tmdbArtworkUrl(title.poster.resolve("en"), "w780"),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
    )
}
