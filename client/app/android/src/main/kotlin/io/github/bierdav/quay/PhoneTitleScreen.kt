package io.github.bierdav.quay

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.Dispatchers
import quay.data.db.SelectPlayableVideos
import quay.data.model.TitleId
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import java.util.Locale

@Composable
internal fun PhoneTitleScreen(titleId: String, store: ProfileSyncStore, library: LibraryRepository) {
    val title by remember(library, titleId) { library.watchTitle(TitleId(titleId)) }
        .collectAsStateWithLifecycle(initialValue = null)
    val videos by remember(store, titleId) {
        store.session.database.titlesQueries.selectPlayableVideos(titleId).asFlow().mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current
    val language = Locale.getDefault().language
    val name = title?.summary?.let { it.name.resolve(language, it.originalTitle) }.orEmpty()
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        title?.let { detail ->
            item { Text(name, style = MaterialTheme.typography.headlineSmall) }
            val overview = detail.overview.resolve(language)
            if (overview.isNotBlank()) item { Text(overview) }
        }
        val playable = videos
        when {
            playable == null -> item { CircularProgressIndicator() }

            playable.isEmpty() -> item { Text("No video is available yet.") }

            else -> items(playable, key = { it.id }) { video ->
                val label = video.playLabel(language)
                Button(
                    onClick = {
                        context.startActivity(
                            PhonePlaybackActivity.intent(
                                context,
                                PlaybackSlot(store.profileId.value, titleId, video.episode_id, video.id),
                                name,
                                label.takeIf { video.episode_id != null },
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(label) }
            }
        }
    }
}

private fun SelectPlayableVideos.playLabel(language: String): String {
    val season = season_number ?: return "Play"
    val episode = episode_number ?: return "Play"
    val number = "S" + season.toString().padStart(2, '0') + "E" + episode.toString().padStart(2, '0')
    val name = episode_name?.resolve(language).orEmpty()
    return if (name.isBlank()) number else "$number · $name"
}
