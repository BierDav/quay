package quay.ui.shared.connect

import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Size
import kotlinx.coroutines.withContext
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.IoDispatcher
import quay.ui.shared.rememberArtworkPreview
import quay.ui.shared.tmdbArtworkUrl

/** The show's rectangular cover for [videoId]: the title's backdrop, else the episode's still, from the library. */
@Composable
internal fun rememberConnectArtwork(store: ProfileSyncStore?, videoId: String): String? {
    val url by produceState<String?>(null, store, videoId) {
        value = store?.let {
            withContext(IoDispatcher) {
                runCatching {
                    it.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
                }.getOrNull()
            }
        }?.let { tmdbArtworkUrl(it.backdrop, "w780") ?: tmdbArtworkUrl(it.still, "w780") }
    }
    return url
}

/** What plays, as the bar shows it: its cover, once loaded, and the tint taken from it. */
@Immutable
internal class ConnectLook(val artwork: Painter?, val tint: ConnectTint)

/** Loads [model] (the cover) once for the bar, and eases into its tint when it arrives. */
@Composable
internal fun rememberConnectLook(model: Any?): ConnectLook {
    val colors = MaterialTheme.colorScheme
    val context = LocalPlatformContext.current
    val request = remember(model, context) {
        model?.let { ImageRequest.Builder(context).data(it).size(Size.ORIGINAL).readablePixels().build() }
    }
    val painter = rememberAsyncImagePainter(request)
    val state by painter.state.collectAsState()
    val loaded = (state as? AsyncImagePainter.State.Success)?.painter
    val seed = remember(loaded) { loaded?.themeColor() }
    val target = remember(seed, colors) {
        seed?.let(ConnectTint::from)
            ?: ConnectTint.neutral(colors.surfaceContainerHighest, colors.surfaceContainer, colors.primary)
    }
    // Colour is an effect: the theme's slow effects spec, so a new show's colour washes in rather than cuts.
    val spec = MaterialTheme.motionScheme.slowEffectsSpec<Color>()
    val tint = ConnectTint(
        container = animateColorAsState(target.container, spec, label = "container").value,
        progress = animateColorAsState(target.progress, spec, label = "progress").value,
        sheet = animateColorAsState(target.sheet, spec, label = "sheet").value,
        accent = animateColorAsState(target.accent, spec, label = "accent").value,
    )
    return ConnectLook(loaded ?: rememberArtworkPreview(model as? String), tint)
}
