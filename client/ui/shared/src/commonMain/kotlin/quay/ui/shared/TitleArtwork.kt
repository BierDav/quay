package quay.ui.shared

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import coil3.compose.AsyncImage
import quay.data.model.TitleSummary

@OptIn(ExperimentalSharedTransitionApi::class)
@Suppress("CompositionLocalAllowlist") // Artwork on both sides of navigation shares the layout's transition scope.
internal val LocalArtworkTransition = staticCompositionLocalOf<SharedTransitionScope?> { null }

fun tmdbArtworkUrl(path: String?, size: String): String? {
    val file = path?.takeIf { it.startsWith('/') && it.length > 1 } ?: return null
    return "https://image.tmdb.org/t/p/$size$file"
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.titleContainerSharedBounds(
    titleId: String,
    shape: androidx.compose.ui.graphics.Shape = androidx.compose.ui.graphics.RectangleShape,
): Modifier {
    val shared = LocalArtworkTransition.current ?: return this
    val destination = LocalNavAnimatedContentScope.current ?: return this
    val motion = MaterialTheme.motionScheme
    return with(shared) {
        sharedBounds(
            sharedContentState = rememberSharedContentState("title-artwork-$titleId"),
            animatedVisibilityScope = destination,
            boundsTransform = { _, _ -> motion.defaultSpatialSpec() },
            resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(
                ContentScale.Crop,
                androidx.compose.ui.Alignment.Center,
            ),
            clipInOverlayDuringTransition = OverlayClip(shape),
        )
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun TitleArtwork(
    title: TitleSummary,
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = androidx.compose.ui.graphics.RectangleShape,
    shared: Boolean = true,
) {
    val artworkModifier = if (shared) {
        modifier.titleContainerSharedBounds(title.id.value, shape)
    } else {
        modifier
    }
    AsyncImage(
        model = tmdbArtworkUrl(title.backdrop, "w780") ?: tmdbArtworkUrl(title.poster.resolve("en"), "w780"),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = artworkModifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
    )
}
