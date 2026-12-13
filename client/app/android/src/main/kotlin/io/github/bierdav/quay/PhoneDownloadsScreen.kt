package io.github.bierdav.quay

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import quay.data.sync.ProfileSyncStore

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

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) "%.1f GB".format(mb / 1024.0) else "%.0f MB".format(mb)
}

private suspend fun resolveDownloadItems(
    context: Context,
    store: ProfileSyncStore,
    progressMap: Map<String, Float>,
): List<DownloadItemUi> = withContext(Dispatchers.IO) {
    progressMap.entries.map { (videoId, prog) ->
        val row = runCatching {
            store.session.database.titlesQueries.selectVideoById(videoId).awaitAsOneOrNull()
        }.getOrNull()
        val lang = java.util.Locale.getDefault().language
        val titleName = row?.title_name?.resolve(lang)?.takeIf { it.isNotBlank() }
            ?: row?.original_title
            ?: "Downloaded video"
        val epLabel = if (row?.season_number != null && row.episode_number != null) {
            val base = "S${row.season_number} E${row.episode_number}"
            val epName = row.episode_name?.resolve(lang)?.takeIf { it.isNotBlank() }
            if (epName != null) "$base · $epName" else base
        } else {
            null
        }
        val artwork = row?.still ?: row?.backdrop ?: row?.poster
        val size = if (prog >= 1f) PhoneDownloads.downloadedSizeBytes(context, videoId) else 0L
        DownloadItemUi(
            videoId = videoId,
            titleId = row?.title_id,
            episodeId = row?.episode_id,
            titleName = titleName,
            subtitle = epLabel,
            imageUrl = artwork?.let { "https://image.tmdb.org/t/p/w500$it" },
            progress = prog,
            sizeBytes = size,
        )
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
        Text(text = "No downloads yet", style = MaterialTheme.typography.titleMedium)
        Text(
            text = "Download episodes from any show to watch offline.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun PhoneDownloadsScreen(store: ProfileSyncStore, onOpenTitle: (String) -> Unit) {
    val context = LocalContext.current
    val progressMap by PhoneDownloads.progress.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<DownloadItemUi>>(emptyList()) }

    LaunchedEffect(context) {
        val onDisk = withContext(Dispatchers.IO) { PhoneDownloads.listDownloadedVideoIds(context) }
        PhoneDownloads.refreshCompleted(context, onDisk)
    }
    LaunchedEffect(progressMap, store) { items = resolveDownloadItems(context, store, progressMap) }

    val active = remember(items) { items.filter { it.progress < 1f } }
    val completed = remember(items) { items.filter { it.progress >= 1f } }

    LazyColumn(
        modifier = Modifier.fillMaxSize()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(text = "Downloads", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        if (active.isEmpty() && completed.isEmpty()) {
            item { EmptyDownloadsState() }
        }
        if (active.isNotEmpty()) {
            item {
                Text(
                    text = "Downloading",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(active, key = { "active-${it.videoId}" }) { item ->
                DownloadRow(
                    item = item,
                    onClick = { item.titleId?.let(onOpenTitle) },
                    onRemove = { PhoneDownloads.remove(context, item.videoId) },
                )
            }
        }
        if (completed.isNotEmpty()) {
            item {
                Text(
                    text = "Downloaded",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(completed, key = { "done-${it.videoId}" }) { item ->
                DownloadRow(
                    item = item,
                    onClick = {
                        item.titleId?.let { tid ->
                            context.startActivity(
                                PhonePlaybackActivity.intent(
                                    context = context,
                                    slot = PlaybackSlot(store.profileId.value, tid, item.episodeId, item.videoId),
                                    title = item.titleName,
                                    episodeTitle = item.subtitle,
                                ),
                            )
                        }
                    },
                    onRemove = { PhoneDownloads.remove(context, item.videoId) },
                )
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun DownloadRow(item: DownloadItemUi, onClick: () -> Unit, onRemove: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier.width(128.dp)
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
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = item.titleName,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.subtitle != null) {
                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.progress < 1f) {
                val speeds by PhoneDownloads.speedBytesPerSec.collectAsStateWithLifecycle()
                val speedText = quay.data.model.formatDownloadSpeed(speeds[item.videoId] ?: 0L)
                val label = if (speedText.isNotEmpty()) {
                    "${(item.progress * 100).toInt()}% • $speedText"
                } else {
                    "${(item.progress * 100).toInt()}%"
                }
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val sizeLabel = formatBytes(item.sizeBytes)
                if (sizeLabel.isNotEmpty()) {
                    Text(
                        text = sizeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = if (item.progress < 1f) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                contentDescription = if (item.progress < 1f) "Cancel download" else "Delete download",
            )
        }
    }
}
