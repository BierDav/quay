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

/**
 * A title's logo (wordmark), large enough to stay sharp where it is drawn largest: the hero's, up to 380 dp wide, is
 * 1140 pixels on a 3× screen, past the 500 pixels of TMDB's largest logo size. TMDB serves logos at its backdrop
 * sizes too, and 1280 pixels covers that without the `original`, which for some logos is a 12 MB PNG thousands of
 * pixels wide. Coil decodes it down to the space it is drawn in. TMDB's SVG logos are SVG at every size.
 */
fun tmdbLogoUrl(path: String?): String? = tmdbArtworkUrl(path, "w1280")

/** The landscape artwork of a library title: its backdrop, or its poster without one. */
fun titleArtworkUrl(title: TitleSummary): String? =
    tmdbArtworkUrl(title.backdrop, "w780") ?: tmdbArtworkUrl(title.poster.resolve("en"), "w780")

@Composable
fun TitleArtwork(title: TitleSummary, modifier: Modifier = Modifier) {
    AsyncImage(
        model = titleArtworkUrl(title),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
    )
}
