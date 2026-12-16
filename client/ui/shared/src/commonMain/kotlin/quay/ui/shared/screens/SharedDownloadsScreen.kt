package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImage
import kotlinx.coroutines.withContext
import quay.data.model.formatDownloadSpeed
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.downloads_cancel
import quay.ui.resources.downloads_delete
import quay.ui.resources.downloads_episodes_reason
import quay.ui.resources.downloads_failed_count
import quay.ui.resources.downloads_group_count
import quay.ui.resources.downloads_none
import quay.ui.resources.downloads_none_body
import quay.ui.resources.downloads_retry
import quay.ui.resources.downloads_show_delete
import quay.ui.resources.downloads_show_stop
import quay.ui.resources.downloads_smart_reason
import quay.ui.resources.downloads_untitled
import quay.ui.resources.nav_downloads
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.pagePadding
import quay.ui.shared.tmdbArtworkUrl

private data class DownloadItemUi(
    val videoId: String,
    val titleId: String?,
    val episodeId: String?,
    val titleName: String,
    val subtitle: String?,
    val imageUrl: String?,
    val titleImageUrl: String?,
    val seasonNumber: Long?,
    val episodeNumber: Long?,
    val progress: Float,
    val sizeBytes: Long,
) {
    val done get() = progress >= 1f
}

/**
 * The downloads of one reason: a show's episodes, which its smart downloads keep on disk and only the whole show
 * starts or stops, or a single film (or a video no longer in the library) with its own controls.
 */
private data class DownloadGroupUi(
    val key: String,
    val show: Boolean,
    val tracked: Boolean,
    val items: List<DownloadItemUi>,
) {
    val first get() = items.first()
    val active get() = items.any { !it.done }
}

internal fun formatFileBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        val tenthsGb = (mb * 10 / 1024.0).toInt()
        "${tenthsGb / 10}.${tenthsGb % 10} GB"
    } else {
        "${mb.toInt().coerceAtLeast(1)} MB"
    }
}

private suspend fun resolveDownloadItems(
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    progressMap: Map<String, Float>,
    language: String,
    untitled: String,
): List<DownloadItemUi> = withContext(IoDispatcher) {
    progressMap.map { (videoId, progress) ->
        val row = runCatching {
            store.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
        }.getOrNull()
        val titleName = row?.title_name?.resolve(language)?.takeIf { it.isNotBlank() }
            ?: row?.original_title
            ?: untitled
        val episodeLabel = if (row?.season_number != null && row.episode_number != null) {
            val base = "S${row.season_number} E${row.episode_number}"
            val episodeName = row.episode_name?.resolve(language)?.takeIf { it.isNotBlank() }
            if (episodeName != null) "$base · $episodeName" else base
        } else {
            null
        }
        val titleArtwork = row?.backdrop ?: row?.poster?.resolve(language)
        DownloadItemUi(
            videoId = videoId,
            titleId = row?.title_id,
            episodeId = row?.episode_id,
            titleName = titleName,
            subtitle = episodeLabel,
            imageUrl = tmdbArtworkUrl(row?.still ?: titleArtwork, "w500"),
            titleImageUrl = tmdbArtworkUrl(titleArtwork, "w500"),
            seasonNumber = row?.season_number,
            episodeNumber = row?.episode_number,
            progress = progress,
            sizeBytes = if (progress >= 1f) platform.downloadedSizeBytes(videoId) else 0L,
        )
    }
}

/** Groups episodes by their show and keeps every other download on its own; groups still downloading come first. */
private fun groupDownloads(items: List<DownloadItemUi>, platform: QuayPlatformBridge): List<DownloadGroupUi> {
    val (episodes, singles) = items.partition { it.titleId != null && it.episodeId != null }
    val shows = episodes.groupBy { it.titleId!! }.map { (titleId, showItems) ->
        DownloadGroupUi(
            key = "show-$titleId",
            show = true,
            tracked = platform.isSeriesTracked(titleId),
            items = showItems.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber })),
        )
    }
    val others = singles.map { DownloadGroupUi(key = "video-${it.videoId}", show = false, tracked = false, listOf(it)) }
    return (shows + others).sortedWith(compareBy({ !it.active }, { it.first.titleName }))
}

@Suppress("LongMethod")
@Composable
fun SharedDownloadsScreen(
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val language = contentLanguage()
    val untitled = quayString(Res.string.downloads_untitled)
    val progressMap by platform.downloadProgress.collectAsStateWithLifecycle()
    val speeds by platform.downloadSpeedBytesPerSec.collectAsStateWithLifecycle()
    val errors by platform.downloadErrors.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<DownloadItemUi>>(emptyList()) }
    // Bumped when a show's smart downloads are turned off, so its group's reason is read again.
    var trackingChanges by remember { mutableIntStateOf(0) }

    LaunchedEffect(platform) {
        val onDisk = withContext(IoDispatcher) { platform.listDownloadedVideoIds() }
        platform.refreshCompletedDownloads(onDisk)
    }
    LaunchedEffect(progressMap, store, language) {
        items = resolveDownloadItems(store, platform, progressMap, language, untitled)
    }
    val groups = remember(items, trackingChanges) { groupDownloads(items, platform) }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize()
            .padding(pagePadding()),
    ) {
        val thumbWidth = if (maxWidth >= 600.dp) 148.dp else 128.dp
        LazyColumn(
            modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = adaptiveHorizontalPadding(maxWidth), vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(
                    text = quayString(Res.string.nav_downloads),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (groups.isEmpty()) {
                item { EmptyDownloadsState() }
            }
            items(groups, key = { it.key }) { group ->
                val play = { item: DownloadItemUi ->
                    item.titleId?.let { titleId ->
                        platform.play(
                            PlaybackRequest(titleId, item.episodeId, item.videoId, item.titleName, item.subtitle),
                        )
                    }
                    Unit
                }
                if (group.show) {
                    ShowDownloads(
                        group = group,
                        speeds = speeds,
                        errors = errors,
                        thumbWidth = thumbWidth,
                        onOpenTitle = { group.first.titleId?.let(onOpenTitle) },
                        onPlay = play,
                        onRetry = {
                            group.items.filter { it.videoId in errors }.forEach { platform.retryDownload(it.videoId) }
                        },
                        onRemove = {
                            group.first.titleId?.let { platform.setSeriesTracked(it, false) }
                            group.items.forEach { platform.removeDownload(it.videoId) }
                            trackingChanges++
                        },
                    )
                } else {
                    val item = group.first
                    DownloadRow(
                        item = item,
                        speedBytesPerSec = speeds[item.videoId] ?: 0L,
                        error = errors[item.videoId],
                        thumbWidth = thumbWidth,
                        onClick = { if (item.done) play(item) else item.titleId?.let(onOpenTitle) },
                        actions = {
                            if (item.videoId in errors) {
                                IconButton(onClick = { platform.retryDownload(item.videoId) }) {
                                    Icon(
                                        Icons.Rounded.Refresh,
                                        contentDescription = quayString(Res.string.downloads_retry),
                                    )
                                }
                            }
                            IconButton(onClick = { platform.removeDownload(item.videoId) }) {
                                Icon(
                                    imageVector = if (item.done) Icons.Rounded.DeleteOutline else Icons.Rounded.Close,
                                    contentDescription = quayString(
                                        if (item.done) Res.string.downloads_delete else Res.string.downloads_cancel,
                                    ),
                                )
                            }
                        },
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

/** A show's downloads: the show with why it downloads, what it has and its only controls, then each episode. */
@Composable
private fun ShowDownloads(
    group: DownloadGroupUi,
    speeds: Map<String, Long>,
    errors: Map<String, String>,
    thumbWidth: Dp,
    onOpenTitle: () -> Unit,
    onPlay: (DownloadItemUi) -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val done = group.items.count { it.done }
    val failed = group.items.count { it.videoId in errors }
    val statusColor = if (failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onOpenTitle),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Artwork(group.first.titleImageUrl, group.first.titleName, thumbWidth * 0.75f, showPlay = false)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        group.first.titleName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (group.tracked) {
                            quayString(Res.string.downloads_smart_reason, SMART_DOWNLOAD_WINDOW)
                        } else {
                            quayString(Res.string.downloads_episodes_reason)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        quayString(Res.string.downloads_group_count, done, group.items.size) +
                            if (failed > 0) " · " + quayString(Res.string.downloads_failed_count, failed) else "",
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                    )
                }
                if (failed > 0) {
                    IconButton(onClick = onRetry) {
                        Icon(Icons.Rounded.Refresh, contentDescription = quayString(Res.string.downloads_retry))
                    }
                }
                IconButton(onClick = onRemove) {
                    Icon(
                        imageVector = if (group.active) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                        contentDescription = quayString(
                            if (group.active) Res.string.downloads_show_stop else Res.string.downloads_show_delete,
                        ),
                    )
                }
            }
            for (item in group.items) {
                DownloadRow(
                    item = item,
                    speedBytesPerSec = speeds[item.videoId] ?: 0L,
                    error = errors[item.videoId],
                    thumbWidth = thumbWidth * 0.75f,
                    title = item.subtitle ?: item.titleName,
                    onClick = { if (item.done) onPlay(item) else onOpenTitle() },
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun EmptyDownloadsState() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.DownloadDone,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp),
        )
        Text(text = quayString(Res.string.downloads_none), style = MaterialTheme.typography.titleMedium)
        Text(
            text = quayString(Res.string.downloads_none_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Artwork(url: String?, description: String, width: Dp, showPlay: Boolean) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier.width(width)
            .aspectRatio(16f / 9f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = description,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (showPlay) {
            Icon(
                Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

/** One download: its progress while it runs, its size once done, or why it failed. [actions] go at the end. */
@Composable
private fun DownloadRow(
    item: DownloadItemUi,
    speedBytesPerSec: Long,
    error: String?,
    thumbWidth: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = item.titleName,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Artwork(item.imageUrl, title, thumbWidth, showPlay = item.done)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (title == item.titleName) {
                item.subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            when {
                item.done -> {
                    val size = formatFileBytes(item.sizeBytes)
                    if (size.isNotEmpty()) {
                        Text(
                            size,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                else -> {
                    val percent = "${(item.progress * 100).toInt()}%"
                    val speed = formatDownloadSpeed(speedBytesPerSec)
                    LinearProgressIndicator(
                        progress = { item.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(4.dp),
                        color = if (error !=
                            null
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                    Text(
                        when {
                            error != null -> "$percent • $error"
                            speed.isNotEmpty() -> "$percent • $speed"
                            else -> percent
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (error !=
                            null
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        actions()
    }
}
