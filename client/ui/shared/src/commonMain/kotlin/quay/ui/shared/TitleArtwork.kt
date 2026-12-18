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

/** The landscape artwork of a library title: its backdrop, or its poster without one. */
fun titleArtworkUrl(title: TitleSummary): String? =
    tmdbArtworkUrl(title.backdrop, "w780") ?: tmdbArtworkUrl(title.poster.resolve("en"), "w780")

@Composable
fun TitleArtwork(title: TitleSummary, modifier: Modifier = Modifier, onReady: () -> Unit = {}) {
    AsyncImage(
        model = titleArtworkUrl(title),
        onSuccess = { onReady() },
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
    )
}
