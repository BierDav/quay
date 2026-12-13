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
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import quay.data.model.formatDownloadSpeed
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.tmdbArtworkUrl

private data class SharedDownloadItem(
    val videoId: String,
    val titleId: String?,
    val episodeId: String?,
    val titleName: String,
    val subtitle: String?,
    val imageUrl: String?,
    val progress: Float,
    val sizeBytes: Long,
)

private fun formatFileBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        val gb = (mb * 10 / 1024.0).toInt()
        "${gb / 10}.${gb % 10} GB"
    } else {
        "${mb.toInt().coerceAtLeast(1)} MB"
    }
}

@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
fun SharedDownloadsScreen(
    store: ProfileSyncStore,
    platform: QuayPlatformBridge,
    onOpenTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
    language: String = "en",
) {
    val progressMap by platform.downloadProgress.collectAsStateWithLifecycle()
    val speedMap by platform.downloadSpeedBytesPerSec.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<SharedDownloadItem>>(emptyList()) }

    LaunchedEffect(progressMap) {
        val diskIds = withContext(Dispatchers.IO) { platform.listDownloadedVideoIds() }
        val allIds = (progressMap.keys + diskIds).distinct()
        val db = store.session.database
        items = withContext(Dispatchers.IO) {
            allIds.map { vid ->
                val p = progressMap[vid] ?: 1f
                val video = runCatching { db.titlesQueries.selectVideoById(vid).awaitAsOneOrNull() }.getOrNull()
                val title = video?.let {
                    runCatching { db.titlesQueries.selectById(it.title_id).awaitAsOneOrNull() }.getOrNull()
                }
                val ep = if (video?.episode_id != null) {
                    runCatching {
                        db.titlesQueries.selectShowEpisodes(video.title_id).awaitAsList()
                            .firstOrNull { it.id == video.episode_id }
                    }.getOrNull()
                } else {
                    null
                }
                val tName = title?.name?.resolve(language, title.original_title) ?: "Downloaded video"
                val sub = ep?.let {
                    val en = it.name.resolve(language)
                    val code = "S${it.season_number} E${it.episode_number}"
                    if (en.isNotBlank()) "$code • $en" else code
                }
                val img = (ep?.still ?: title?.backdrop ?: title?.poster?.resolve(language))?.let {
                    tmdbArtworkUrl(it, "w500")
                }
                val size = if (p >= 1f) platform.downloadedSizeBytes(vid) else 0L
                SharedDownloadItem(vid, video?.title_id, video?.episode_id, tName, sub, img, p, size)
            }
        }
    }

    val active = remember(items) { items.filter { it.progress < 1f } }
    val completed = remember(items) { items.filter { it.progress >= 1f } }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val horizontalPad = if (maxWidth >= 840.dp) 28.dp else 16.dp
        val thumbWidth = if (maxWidth >= 600.dp) 148.dp else 124.dp

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = horizontalPad, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(text = "Downloads", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            if (active.isEmpty() && completed.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Rounded.DownloadDone,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(40.dp),
                        )
                        Text(text = "No downloads yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Download episodes from any show to watch offline.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (active.isNotEmpty()) {
                item { Text(text = "Downloading", style = MaterialTheme.typography.titleMedium) }
                items(active, key = { "a-${it.videoId}" }) { item ->
                    SharedDownloadRow(
                        item = item,
                        speedBytesPerSec = speedMap[item.videoId] ?: 0L,
                        thumbWidth = thumbWidth,
                        onClick = { item.titleId?.let(onOpenTitle) },
                        onRemove = { platform.removeDownload(item.videoId) },
                    )
                }
            }
            if (completed.isNotEmpty()) {
                item { Text(text = "Downloaded", style = MaterialTheme.typography.titleMedium) }
                items(completed, key = { "d-${it.videoId}" }) { item ->
                    SharedDownloadRow(
                        item = item,
                        speedBytesPerSec = 0L,
                        thumbWidth = thumbWidth,
                        onClick = {
                            item.titleId?.let { tid ->
                                platform.play(
                                    PlaybackRequest(
                                        titleId = tid,
                                        episodeId = item.episodeId,
                                        videoId = item.videoId,
                                        title = item.titleName,
                                        subtitle = item.subtitle,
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
private fun SharedDownloadRow(
    item: SharedDownloadItem,
    speedBytesPerSec: Long,
    thumbWidth: Dp,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .width(thumbWidth)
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
                    modifier = Modifier.size(30.dp),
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
                val speedText = formatDownloadSpeed(speedBytesPerSec)
                val label = if (speedText.isNotEmpty()) {
                    "${(item.progress * 100).toInt()}% • $speedText"
                } else {
                    "${(item.progress * 100).toInt()}%"
                }
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                )
                Text(label, style = MaterialTheme.typography.labelSmall)
            } else {
                val sz = formatFileBytes(item.sizeBytes)
                if (sz.isNotEmpty()) {
                    Text(
                        sz,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = if (item.progress < 1f) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                contentDescription = if (item.progress < 1f) "Cancel" else "Delete",
            )
        }
    }
}
