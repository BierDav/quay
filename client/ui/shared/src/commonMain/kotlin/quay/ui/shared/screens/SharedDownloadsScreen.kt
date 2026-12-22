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
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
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
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.download.DownloadOrder
import quay.data.download.DownloadState
import quay.data.download.DownloadStatus
import quay.data.model.formatDownloadSpeed
import quay.data.sync.ProfileSyncStore
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.downloads_cancel
import quay.ui.resources.downloads_delete
import quay.ui.resources.downloads_episodes_reason
import quay.ui.resources.downloads_failed_count
import quay.ui.resources.downloads_group_count
import quay.ui.resources.downloads_in_progress
import quay.ui.resources.downloads_none
import quay.ui.resources.downloads_none_body
import quay.ui.resources.downloads_retry
import quay.ui.resources.downloads_show_delete
import quay.ui.resources.downloads_show_stop
import quay.ui.resources.downloads_size_of
import quay.ui.resources.downloads_smart_reason
import quay.ui.resources.downloads_status_paused_metered
import quay.ui.resources.downloads_status_paused_stream
import quay.ui.resources.downloads_status_queued
import quay.ui.resources.downloads_total
import quay.ui.resources.downloads_total_remaining
import quay.ui.resources.downloads_untitled
import quay.ui.resources.nav_downloads
import quay.ui.shared.ArtworkImage
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.pagePadding
import quay.ui.shared.restore.rememberPageListState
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
    val state: DownloadState,
    /** What is on this device: all of it once done, what it saved so far before. */
    val sizeBytes: Long,
) {
    /** About how big it is once done; 0 while that is not known. */
    val totalBytes get() = if (done) sizeBytes else state.totalBytes
    val done get() = state.done
    val failed get() = state.status == DownloadStatus.FAILED

    /** Where a retry waits in the queue if the download kept no order, such as one from before Quay kept it. */
    val order: DownloadOrder
        get() = when {
            titleId == null -> DownloadOrder(videoId)

            seasonNumber != null && episodeNumber != null ->
                DownloadOrder(titleId, seasonNumber.toInt(), episodeNumber.toInt())

            else -> DownloadOrder(titleId)
        }
}

/**
 * The downloads of one reason: a show's episodes, which keep next holds on disk and only the whole show starts or
 * stops, or a single film (or a video no longer in the library) with its own controls.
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
    states: Map<String, DownloadState>,
    language: String,
    untitled: String,
): List<DownloadItemUi> = withContext(IoDispatcher) {
    states.map { (videoId, state) ->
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
            state = state,
            sizeBytes = if (state.done) platform.downloadedSizeBytes(videoId) else state.bytes,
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

/** How big a download is: its size once done, what it saved of about how much before, or null if nothing yet. */
@Composable
private fun sizeText(item: DownloadItemUi): String? {
    val saved = formatFileBytes(item.sizeBytes)
    val total = formatFileBytes(item.totalBytes)
    return when {
        item.done -> saved.ifEmpty { null }
        total.isNotEmpty() -> quayString(Res.string.downloads_size_of, saved.ifEmpty { "0 MB" }, total)
        else -> saved.ifEmpty { null }
    }
}

/** What every download takes on this device, and about how much more the running ones still fetch. */
@Composable
private fun totalText(items: List<DownloadItemUi>): String? {
    val onDevice = items.sumOf { it.sizeBytes }
    val remaining = items.filter { !it.done }.sumOf { (it.totalBytes - it.sizeBytes).coerceAtLeast(0L) }
    if (onDevice <= 0L && remaining <= 0L) return null
    val total = formatFileBytes(onDevice).ifEmpty { "0 MB" }
    val more = formatFileBytes(remaining)
    return if (more.isEmpty()) {
        quayString(Res.string.downloads_total, total)
    } else {
        quayString(Res.string.downloads_total_remaining, total, more)
    }
}

/** What a download is doing now, in a few words; null once it is done. */
@Composable
private fun statusText(state: DownloadState): String? = when (state.status) {
    DownloadStatus.DONE -> null

    DownloadStatus.FAILED -> state.error

    DownloadStatus.QUEUED -> quayString(Res.string.downloads_status_queued)

    DownloadStatus.WAITING_FOR_STREAM -> quayString(Res.string.downloads_status_paused_stream)

    DownloadStatus.WAITING_FOR_UNMETERED -> quayString(Res.string.downloads_status_paused_metered)

    DownloadStatus.DOWNLOADING -> formatDownloadSpeed(state.bytesPerSecond).ifEmpty { null }
        ?: quayString(Res.string.downloads_in_progress)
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
    val states by platform.downloads.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<DownloadItemUi>>(emptyList()) }
    // Bumped when a show's keep next is turned off, so its group's reason is read again.
    var trackingChanges by remember { mutableIntStateOf(0) }

    LaunchedEffect(platform) { platform.refreshDownloads() }
    LaunchedEffect(states, store, language) {
        items = resolveDownloadItems(store, platform, states, language, untitled)
    }
    val groups = remember(items, trackingChanges) { groupDownloads(items, platform) }
    val play = { item: DownloadItemUi ->
        val titleId = item.titleId
        if (titleId != null) {
            platform.play(PlaybackRequest(titleId, item.episodeId, item.videoId, item.titleName, item.subtitle))
            item.episodeId?.let { scope.launch { keepNextFrom(platform, store, titleId, it, item.titleName) } }
        }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize()
            .padding(pagePadding()),
    ) {
        val thumbWidth = if (maxWidth >= 600.dp) 148.dp else 128.dp
        LazyColumn(
            state = rememberPageListState(),
            modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = adaptiveHorizontalPadding(maxWidth), vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = quayString(Res.string.nav_downloads),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    totalText(items)?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (groups.isEmpty()) {
                item { EmptyDownloadsState() }
            }
            items(groups, key = { it.key }) { group ->
                if (group.show) {
                    ShowDownloads(
                        group = group,
                        thumbWidth = thumbWidth,
                        onOpenTitle = { group.first.titleId?.let(onOpenTitle) },
                        onPlay = play,
                        onRetry = {
                            group.items.filter { it.failed }.forEach { platform.retryDownload(it.videoId, it.order) }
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
                        thumbWidth = thumbWidth,
                        onClick = { if (item.done) play(item) else item.titleId?.let(onOpenTitle) },
                        actions = {
                            if (item.failed) {
                                IconButton(onClick = { platform.retryDownload(item.videoId, item.order) }) {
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

/** What a show's downloads are doing together: the most pressing state of any of them. */
@Composable
private fun groupActivity(items: List<DownloadItemUi>): String? {
    val running = items.filter { it.state.status == DownloadStatus.DOWNLOADING }
    val waiting = items.map { it.state.status }
    return when {
        running.isNotEmpty() -> listOfNotNull(
            quayString(Res.string.downloads_in_progress),
            formatDownloadSpeed(running.sumOf { it.state.bytesPerSecond }).ifEmpty { null },
        ).joinToString(" · ")

        DownloadStatus.WAITING_FOR_STREAM in waiting -> quayString(Res.string.downloads_status_paused_stream)

        DownloadStatus.WAITING_FOR_UNMETERED in waiting -> quayString(Res.string.downloads_status_paused_metered)

        DownloadStatus.QUEUED in waiting -> quayString(Res.string.downloads_status_queued)

        else -> null
    }
}

/**
 * A show's downloads: why it downloads, how far it got and what it does now, its only controls, then each episode
 * with its own progress and state.
 */
@Suppress("LongMethod")
@Composable
private fun ShowDownloads(
    group: DownloadGroupUi,
    thumbWidth: Dp,
    onOpenTitle: () -> Unit,
    onPlay: (DownloadItemUi) -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    val done = group.items.count { it.done }
    val failed = group.items.count { it.failed }
    val activity = groupActivity(group.items)
    val status = listOfNotNull(
        quayString(Res.string.downloads_group_count, done, group.items.size),
        formatFileBytes(group.items.sumOf { it.sizeBytes }).ifEmpty { null },
        activity,
        if (failed > 0) quayString(Res.string.downloads_failed_count, failed) else null,
    ).joinToString(" · ")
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            if (group.tracked) Icons.Rounded.Autorenew else Icons.Rounded.Download,
                            contentDescription = null,
                            tint = if (group.tracked) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(16.dp),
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
                    }
                    Text(status, style = MaterialTheme.typography.labelMedium, color = statusColor)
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
            if (group.active) {
                val progress = group.items.map { it.state.progress.coerceIn(0f, 1f) }.average().toFloat()
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = if (failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            for (item in group.items) {
                DownloadRow(
                    item = item,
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
            ArtworkImage(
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

/** One download: its progress, size and what it is doing while it runs, its size once done, or why it failed. */
@Composable
private fun DownloadRow(
    item: DownloadItemUi,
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
            if (item.done) {
                val size = sizeText(item)
                if (size != null) {
                    Text(
                        size,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                val color = if (item.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                LinearProgressIndicator(
                    progress = { item.state.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = color,
                )
                val percent = "${(item.state.progress * 100).toInt()}%"
                Text(
                    listOfNotNull(percent, sizeText(item), statusText(item.state)).joinToString(" • "),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (item.failed) color else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        actions()
    }
}
