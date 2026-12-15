package quay.ui.shared.connect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImage
import kotlinx.coroutines.withContext
import quay.api.generated.models.ConnectDevice
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.connect_back_10
import quay.ui.resources.connect_collapse
import quay.ui.resources.connect_devices
import quay.ui.resources.connect_forward_30
import quay.ui.resources.connect_open
import quay.ui.resources.connect_other_device
import quay.ui.resources.connect_other_devices
import quay.ui.resources.connect_pause
import quay.ui.resources.connect_play
import quay.ui.resources.connect_playing_on
import quay.ui.resources.connect_stop
import quay.ui.resources.connect_title
import quay.ui.shared.IoDispatcher
import quay.ui.shared.tmdbArtworkUrl

/** The episode still or the title's backdrop for [videoId], from the synced library. */
@Composable
internal fun rememberConnectArtwork(store: ProfileSyncStore?, videoId: String): String? {
    val url by produceState<String?>(null, store, videoId) {
        value = store?.let {
            withContext(IoDispatcher) {
                runCatching {
                    it.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
                }.getOrNull()
            }
        }?.let { tmdbArtworkUrl(it.still, "w780") ?: tmdbArtworkUrl(it.backdrop, "w780") }
    }
    return url
}

/** The mini player: what the other device plays, on which, play/pause, and the way into the controller. */
@Composable
internal fun ConnectBar(
    connect: QuayConnect,
    playing: RemotePlayback,
    store: ProfileSyncStore?,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val artwork = rememberConnectArtwork(store, playing.playback.videoId)
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().clickable(onClick = onExpand)) {
        Row(
            Modifier.fillMaxSize().padding(start = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AsyncImage(
                model = artwork,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerLow),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    playing.playback.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(playing.device.kind.icon(), null, Modifier.size(14.dp), tint = colors.primary)
                    Text(
                        playing.playback.subtitle?.let { "${playing.device.name} · $it" } ?: playing.device.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PlayPauseButton(connect, playing)
            IconButton(onClick = onExpand) {
                Icon(Icons.Rounded.Devices, contentDescription = quayString(Res.string.connect_open))
            }
        }
        ProgressLine(playing, Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp))
    }
}

@Composable
private fun ProgressLine(playing: RemotePlayback, modifier: Modifier = Modifier) {
    val fraction = if (playing.durationSeconds >
        0
    ) {
        (playing.positionSeconds / playing.durationSeconds).toFloat()
    } else {
        0f
    }
    Box(modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp))) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)))
        Box(
            Modifier.fillMaxHeight().fillMaxWidth(
                fraction.coerceIn(0f, 1f),
            ).background(MaterialTheme.colorScheme.primary),
        )
    }
}

@Composable
private fun PlayPauseButton(connect: QuayConnect, playing: RemotePlayback, modifier: Modifier = Modifier) {
    IconButton(
        onClick = { if (playing.paused) connect.resume(playing.device) else connect.pause(playing.device) },
        modifier = modifier,
    ) {
        Icon(
            if (playing.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
            contentDescription = quayString(if (playing.paused) Res.string.connect_play else Res.string.connect_pause),
        )
    }
}

/** With nothing playing elsewhere: the way to the device list, saying how many are around. */
@Composable
internal fun ConnectPill(others: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxSize().clickable(onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Devices, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(
            if (others == 1) {
                quayString(Res.string.connect_other_device)
            } else {
                quayString(Res.string.connect_other_devices, others)
            },
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The full controller: what plays and where, its artwork, a scrubber and the controls, then every device to
 * move it to. With nothing playing elsewhere it is just the device list. [dragHandleModifier] goes on the header, so
 * pulling it down collapses the sheet.
 */
@Composable
internal fun ConnectSheetContent(
    connect: QuayConnect,
    nowPlaying: RemotePlayback?,
    devices: List<ConnectDevice>,
    online: Boolean,
    store: ProfileSyncStore?,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    dragHandleModifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(
            dragHandleModifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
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
            if (nowPlaying != null) NowPlayingSection(connect, nowPlaying, store)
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
private fun NowPlayingSection(connect: QuayConnect, playing: RemotePlayback, store: ProfileSyncStore?) {
    val artwork = rememberConnectArtwork(store, playing.playback.videoId)
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AsyncImage(
            model = artwork,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(20.dp))
                .background(colors.surfaceContainerHigh),
        )
        Column {
            Text(playing.playback.title, style = MaterialTheme.typography.headlineSmall, maxLines = 2)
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
            FilledIconButton(
                onClick = { if (playing.paused) connect.resume(playing.device) else connect.pause(playing.device) },
                modifier = Modifier.size(64.dp),
            ) {
                Icon(
                    if (playing.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    contentDescription = quayString(
                        if (playing.paused) Res.string.connect_play else Res.string.connect_pause,
                    ),
                    modifier = Modifier.size(36.dp),
                )
            }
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
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                formatPlaybackTime(playing.durationSeconds),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private const val BACK_SECONDS = 10.0
private const val FORWARD_SECONDS = 30.0
