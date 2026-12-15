package quay.ui.shared.connect

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Size
import kotlinx.coroutines.withContext
import quay.api.generated.models.ConnectDevice
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_back_10
import quay.ui.resources.connect_collapse
import quay.ui.resources.connect_devices
import quay.ui.resources.connect_forward_30
import quay.ui.resources.connect_playing_on
import quay.ui.resources.connect_stop
import quay.ui.resources.connect_title
import quay.ui.shared.IoDispatcher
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

/** What plays, as the bar and the controller show it: its cover, once loaded, and the tint taken from it. */
@Immutable
internal class ConnectLook(val artwork: Painter?, val tint: ConnectTint)

/** Loads [model] (the cover) once for the bar and the controller, and eases into its tint when it arrives. */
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
    return ConnectLook(loaded, tint)
}

/**
 * The phone's full controller: what plays and where, its cover, a scrubber and the controls, then every device to
 * move it to. With nothing playing elsewhere it is just the device list. [shared] measures the cover and title so
 * they can ride in from the bar; [hideShared] hides them here meanwhile.
 */
@Composable
internal fun ConnectSheetContent(
    connect: QuayConnect,
    nowPlaying: RemotePlayback?,
    devices: List<ConnectDevice>,
    online: Boolean,
    look: ConnectLook,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    shared: SharedBounds? = null,
    hideShared: Boolean = false,
) {
    Column(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onCollapse) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = quayString(Res.string.connect_collapse))
            }
            Text(
                nowPlaying?.let { quayString(Res.string.connect_playing_on, it.device.name) }
                    ?: quayString(Res.string.connect_title),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (nowPlaying != null) NowPlayingSection(connect, nowPlaying, look, shared, hideShared)
            Text(
                quayString(Res.string.connect_devices),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            ConnectDeviceList(connect, devices, online, Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun NowPlayingSection(
    connect: QuayConnect,
    playing: RemotePlayback,
    look: ConnectLook,
    shared: SharedBounds?,
    hideShared: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val hidden = Modifier.graphicsLayer { if (hideShared) alpha = 0f }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ConnectCover(
            look,
            corner = SHEET_COVER_CORNER,
            modifier = Modifier.fillMaxWidth().then(shared?.measure(SharedBounds.Part.SheetCover) ?: Modifier)
                .then(hidden),
        )
        Column {
            Text(
                playing.playback.title,
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.then(shared?.measure(SharedBounds.Part.SheetTitle) ?: Modifier).then(hidden),
            )
            playing.playback.subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        Scrubber(connect, playing)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { connect.stop(playing.device) }) {
                Icon(Icons.Rounded.Stop, contentDescription = quayString(Res.string.connect_stop))
            }
            IconButton(onClick = { connect.seek(playing.device, playing.positionSeconds - BACK_SECONDS) }) {
                Icon(Icons.Rounded.Replay10, contentDescription = quayString(Res.string.connect_back_10))
            }
            PlayPauseToggle(connect, playing, look, size = SHEET_PLAY_SIZE)
            IconButton(onClick = { connect.seek(playing.device, playing.positionSeconds + FORWARD_SECONDS) }) {
                Icon(Icons.Rounded.Forward30, contentDescription = quayString(Res.string.connect_forward_30))
            }
            Spacer(Modifier.width(48.dp))
        }
    }
}

@Composable
private fun Scrubber(connect: QuayConnect, playing: RemotePlayback) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = playing.durationSeconds.takeIf { it > 0 } ?: 1.0
    val fraction = dragging ?: (playing.positionSeconds / duration).toFloat().coerceIn(0f, 1f)
    val time = MaterialTheme.typography.labelMedium.tabular()
    Column {
        Slider(
            value = fraction,
            // The default track still to come (secondaryContainer) all but vanishes on the sheet.
            colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.outline),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { connect.seek(playing.device, it * duration) }
                dragging = null
            },
            enabled = playing.durationSeconds > 0,
        )
        Row(Modifier.fillMaxWidth()) {
            Text(
                formatPlaybackTime(fraction * duration),
                style = time,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                formatPlaybackTime(playing.durationSeconds),
                style = time,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val SHEET_PLAY_SIZE = 72.dp
private const val BACK_SECONDS = 10.0
private const val FORWARD_SECONDS = 30.0
