package quay.ui.shared.connect

import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import quay.api.generated.models.ConnectPlayback
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.IoDispatcher
import quay.ui.shared.rememberArtworkPreview
import quay.ui.shared.tmdbArtworkUrl
import kotlin.time.Duration.Companion.seconds

/** Stands in for a cover's address while the library may still tell it. */
internal data object CoverComing

/**
 * The address of the show's rectangular cover for [playback]: the title's backdrop, else the episode's still, from the
 * library. It follows the library, which on a new device syncs while something already plays elsewhere: until the
 * title is there or the first sync is through, it is [CoverComing]. Null when there is no cover.
 */
@Composable
internal fun rememberConnectArtwork(store: ProfileSyncStore?, playback: ConnectPlayback): Any? {
    if (store == null) return null
    val cover by produceState<Any?>(CoverComing, store, playback.titleId, playback.episodeId) {
        val rows = store.session.database.titlesQueries
            .selectArtwork(titleId = playback.titleId, episodeId = playback.episodeId.orEmpty())
            .asFlow()
            .mapToOneOrNull(IoDispatcher)
        combine(rows, store.powerSync.currentStatus.asFlow()) { row, sync ->
            when {
                row != null -> tmdbArtworkUrl(row.backdrop, "w780") ?: tmdbArtworkUrl(row.still, "w780")
                sync.hasSynced == true -> null
                else -> CoverComing
            }
        }.catch {
            // A query cancelled as the profile closes ends here, as the page does. Any other failure costs the cover.
            if (it is CancellationException) throw it
            emit(null)
        }.collect { value = it }
    }
    return cover
}

/**
 * What plays, as the bar shows it: its cover, once loaded, and the tint taken from it. Without a cover, [coming] says
 * whether one may still arrive.
 */
@Immutable
internal class ConnectLook(val artwork: Painter?, val tint: ConnectTint, val coming: Boolean)

/**
 * Loads [model] (the cover, or [CoverComing]) once for the bar, and eases into its tint when it arrives. Once
 * [playing], the title or episode, has gone [COVER_WAIT] without a cover, none counts as coming any more; one that
 * arrives later still shows.
 */
@Composable
internal fun rememberConnectLook(model: Any?, playing: Any?): ConnectLook {
    val colors = MaterialTheme.colorScheme
    val context = LocalPlatformContext.current
    val source = model.takeUnless { it == CoverComing }
    val request = remember(source, context) {
        source?.let { ImageRequest.Builder(context).data(it).size(Size.ORIGINAL).readablePixels().build() }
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
    // The painter still has the last cover's result in the frame a new one is asked for.
    val failed = source != null && (state as? AsyncImagePainter.State.Error)?.result?.request?.data == source
    val artwork = loaded ?: rememberArtworkPreview(source as? String)
    // Neither has to end by itself: the library's first sync, and a request in the browser, which sets no timeout.
    var overdue by remember(playing) { mutableStateOf(false) }
    LaunchedEffect(playing) {
        delay(COVER_WAIT)
        overdue = true
    }
    return ConnectLook(artwork, tint, coming = artwork == null && model != null && !failed && !overdue)
}

/** How long a missing cover may still seem to come. */
private val COVER_WAIT = 10.seconds
