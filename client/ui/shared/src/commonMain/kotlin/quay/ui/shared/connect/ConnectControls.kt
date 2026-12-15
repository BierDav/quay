package quay.ui.shared.connect

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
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
    val target = seed?.let(ConnectTint::from)
        ?: ConnectTint.neutral(colors.surfaceContainerHighest, colors.surfaceContainer, colors.primary)
    val spec = tween<Color>(TINT_MS)
    val tint = ConnectTint(
        container = animateColorAsState(target.container, spec).value,
        progress = animateColorAsState(target.progress, spec).value,
        sheet = animateColorAsState(target.sheet, spec).value,
        accent = animateColorAsState(target.accent, spec).value,
    )
    return ConnectLook(loaded, tint)
}

/** The cover in a rounded 16:9 frame, a quiet block until it has loaded. */
@Composable
private fun ConnectCover(look: ConnectLook, corner: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(corner))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
    ) {
        look.artwork?.let {
            Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

/**
 * The mini player: the show's cover, what plays with its episode beside it, on which device, and play/pause. Its
 * fill (the tint and the progress growing from the left) is the overlay's; a tap anywhere opens the controller.
 */
@Composable
internal fun ConnectBar(
    connect: QuayConnect,
    playing: RemotePlayback,
    look: ConnectLook,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxSize()
            .clickable(onClickLabel = quayString(Res.string.connect_open), onClick = onExpand)
            .padding(start = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ConnectCover(look, corner = 8.dp, modifier = Modifier.height(BAR_COVER_HEIGHT))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TitleLine(playing.playback.title, playing.playback.subtitle)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(playing.device.kind.icon(), null, Modifier.size(14.dp), tint = look.tint.accent)
                Text(
                    playing.device.name,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.tint.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = { connect.togglePause(playing) }) { PlayPauseIcon(playing.paused) }
    }
}

/**
 * The title and, after it on the same line, the episode in the quieter subtitle colour. The title gives way first:
 * the episode keeps its room unless the title would shrink below [TITLE_SHARE] of the line.
 */
@Composable
private fun TitleLine(title: String, subtitle: String?, modifier: Modifier = Modifier) {
    Layout(
        content = {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val gap = TITLE_GAP.roundToPx()
        val titleWants = measurables[0].maxIntrinsicWidth(constraints.maxHeight)
        val second = measurables.getOrNull(1)?.let {
            val room = width - gap - minOf(titleWants, (width * TITLE_SHARE).toInt())
            it.measure(Constraints(maxWidth = room.coerceAtLeast(0)))
        }
        val first = measurables[0].measure(
            Constraints(maxWidth = (width - (second?.let { it.width + gap } ?: 0)).coerceAtLeast(0)),
        )
        val baseline = maxOf(first[FirstBaseline], second?.get(FirstBaseline) ?: 0)
        val height = maxOf(
            baseline - first[FirstBaseline] + first.height,
            second?.let { baseline - it[FirstBaseline] + it.height } ?: 0,
        )
        layout(width, height) {
            first.place(0, baseline - first[FirstBaseline])
            second?.place(first.width + gap, baseline - second[FirstBaseline])
        }
    }
}

/** Play or pause, turning and fading into the other as the state changes. */
@Composable
internal fun PlayPauseIcon(paused: Boolean, modifier: Modifier = Modifier) {
    AnimatedContent(
        targetState = paused,
        transitionSpec = {
            (fadeIn(tween(ICON_MS, delayMillis = ICON_MS / 3)) + scaleIn(tween(ICON_MS), initialScale = 0.6f))
                .togetherWith(fadeOut(tween(ICON_MS / 2)) + scaleOut(tween(ICON_MS), targetScale = 0.6f))
                .using(SizeTransform(clip = false))
        },
        contentAlignment = Alignment.Center,
        label = "play-pause",
    ) { showPlay ->
        val turn by transition.animateFloat({ tween(ICON_MS) }, label = "turn") {
            if (it == EnterExitState.Visible) {
                0f
            } else if (showPlay) {
                -ICON_TURN
            } else {
                ICON_TURN
            }
        }
        Icon(
            if (showPlay) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
            contentDescription = quayString(if (showPlay) Res.string.connect_play else Res.string.connect_pause),
            modifier = modifier.graphicsLayer { rotationZ = turn },
        )
    }
}

private fun QuayConnect.togglePause(playing: RemotePlayback) =
    if (playing.paused) resume(playing.device) else pause(playing.device)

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
    look: ConnectLook,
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
            if (nowPlaying != null) NowPlayingSection(connect, nowPlaying, look)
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
private fun NowPlayingSection(connect: QuayConnect, playing: RemotePlayback, look: ConnectLook) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ConnectCover(look, corner = 20.dp, modifier = Modifier.fillMaxWidth())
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
            FilledIconButton(onClick = { connect.togglePause(playing) }, modifier = Modifier.size(64.dp)) {
                PlayPauseIcon(playing.paused, Modifier.size(36.dp))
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

private val BAR_COVER_HEIGHT = 40.dp
private val TITLE_GAP = 6.dp
private const val TITLE_SHARE = 0.4f
private const val ICON_MS = 220
private const val ICON_TURN = 90f
private const val TINT_MS = 400
private const val BACK_SECONDS = 10.0
private const val FORWARD_SECONDS = 30.0
