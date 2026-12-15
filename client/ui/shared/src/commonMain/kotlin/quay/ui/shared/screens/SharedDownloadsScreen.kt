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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import quay.ui.resources.downloads_done
import quay.ui.resources.downloads_in_progress
import quay.ui.resources.downloads_none
import quay.ui.resources.downloads_none_body
import quay.ui.resources.downloads_untitled
import quay.ui.resources.nav_downloads
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.tmdbArtworkUrl

private data class DownloadItemUi(
    val videoId: String,
    val titleId: String?,
    val episodeId: String?,
    val titleName: String,
    val subtitle: String?,
    val imageUrl: String?,
    val progress: Float,
    val sizeBytes: Long,
)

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
        val artwork = row?.still ?: row?.backdrop ?: row?.poster?.resolve(language)
        DownloadItemUi(
            videoId = videoId,
            titleId = row?.title_id,
            episodeId = row?.episode_id,
            titleName = titleName,
            subtitle = episodeLabel,
            imageUrl = tmdbArtworkUrl(artwork, "w500"),
            progress = progress,
            sizeBytes = if (progress >= 1f) platform.downloadedSizeBytes(videoId) else 0L,
        )
    }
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
    var items by remember { mutableStateOf<List<DownloadItemUi>>(emptyList()) }

    LaunchedEffect(platform) {
        val onDisk = withContext(IoDispatcher) { platform.listDownloadedVideoIds() }
        platform.refreshCompletedDownloads(onDisk)
    }
    LaunchedEffect(progressMap, store, language) {
        items = resolveDownloadItems(store, platform, progressMap, language, untitled)
    }

    val active = remember(items) { items.filter { it.progress < 1f } }
    val completed = remember(items) { items.filter { it.progress >= 1f } }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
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
            if (active.isEmpty() && completed.isEmpty()) {
                item { EmptyDownloadsState() }
            }
            if (active.isNotEmpty()) {
                item { SectionLabel(quayString(Res.string.downloads_in_progress)) }
                items(active, key = { "active-${it.videoId}" }) { item ->
                    DownloadRow(
                        item = item,
                        speedBytesPerSec = speeds[item.videoId] ?: 0L,
                        thumbWidth = thumbWidth,
                        onClick = { item.titleId?.let(onOpenTitle) },
                        onRemove = { platform.removeDownload(item.videoId) },
                    )
                }
            }
            if (completed.isNotEmpty()) {
                item { SectionLabel(quayString(Res.string.downloads_done)) }
                items(completed, key = { "done-${it.videoId}" }) { item ->
                    DownloadRow(
                        item = item,
                        speedBytesPerSec = 0L,
                        thumbWidth = thumbWidth,
                        onClick = {
                            item.titleId?.let { titleId ->
                                platform.play(
                                    PlaybackRequest(
                                        titleId,
                                        item.episodeId,
                                        item.videoId,
                                        item.titleName,
                                        item.subtitle,
                                    ),
                                )
                            }
                        },
                        onRemove = { platform.removeDownload(item.videoId) },
                    )
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text = text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun DownloadRow(
    item: DownloadItemUi,
    speedBytesPerSec: Long,
    thumbWidth: Dp,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier.width(thumbWidth)
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(0.75.dp, Color.White.copy(alpha = 0.14f), shape),
            contentAlignment = Alignment.Center,
        ) {
            if (item.imageUrl != null) {
                AsyncImage(
                    model = item.imageUrl,
                    contentDescription = item.titleName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (item.progress >= 1f) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                item.titleName,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            item.subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.progress < 1f) {
                val percent = "${(item.progress * 100).toInt()}%"
                val speed = formatDownloadSpeed(speedBytesPerSec)
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                )
                Text(
                    if (speed.isNotEmpty()) "$percent • $speed" else percent,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val size = formatFileBytes(item.sizeBytes)
                if (size.isNotEmpty()) {
                    Text(
                        size,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = if (item.progress < 1f) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                contentDescription = quayString(
                    if (item.progress < 1f) Res.string.downloads_cancel else Res.string.downloads_delete,
                ),
            )
        }
    }
}
