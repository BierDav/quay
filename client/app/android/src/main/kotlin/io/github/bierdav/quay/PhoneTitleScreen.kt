package io.github.bierdav.quay

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import quay.data.db.SelectPlayableVideos
import quay.data.model.TitleId
import quay.data.repository.LibraryRepository
import quay.data.sync.ProfileSyncStore
import java.util.Locale

@Composable
internal fun PhoneTitleScreen(titleId: String, store: ProfileSyncStore, library: LibraryRepository, auth: PhoneAuth) {
    val title by remember(library, titleId) { library.watchTitle(TitleId(titleId)) }
        .collectAsStateWithLifecycle(initialValue = null)
    val videos by remember(store, titleId) {
        store.session.database.titlesQueries.selectPlayableVideos(titleId).asFlow().mapToList(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = null)
    var selectedVideo by rememberSaveable(store.profileId.value, titleId) { mutableStateOf<String?>(null) }
    val videoId = selectedVideo
    if (videoId != null) {
        PhoneVideoPlayer(videoId, auth) { selectedVideo = null }
    } else {
        val language = Locale.getDefault().language
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            title?.let { detail ->
                item {
                    Text(
                        detail.summary.name.resolve(language, detail.summary.originalTitle),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                }
                val overview = detail.overview.resolve(language)
                if (overview.isNotBlank()) item { Text(overview) }
            }
            val playable = videos
            when {
                playable == null -> item { CircularProgressIndicator() }

                playable.isEmpty() -> item { Text("No video is available yet.") }

                else -> items(playable, key = { it.id }) { video ->
                    Button(onClick = { selectedVideo = video.id }, modifier = Modifier.fillMaxWidth()) {
                        Text(video.playLabel(language))
                    }
                }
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

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun PhoneVideoPlayer(videoId: String, auth: PhoneAuth, close: () -> Unit) {
    val context = LocalContext.current
    var player by remember(videoId) { mutableStateOf<ExoPlayer?>(null) }
    var playbackError by remember(videoId) { mutableStateOf<String?>(null) }
    var retry by remember(videoId) { mutableIntStateOf(0) }
    DisposableEffect(context, videoId) {
        val instance = ExoPlayer.Builder(context).build()
        instance.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                playbackError = "Playback stopped. Try again."
            }
        })
        player = instance
        onDispose { instance.release() }
    }
    BackHandler(onBack = close)
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { player?.pause() }
    LaunchedEffect(player, videoId, retry) {
        val instance = player ?: return@LaunchedEffect
        playbackError = null
        try {
            val playback = auth.startPlayback(videoId)
            val item = MediaItem.Builder().setUri(playback.streamUrl).setMimeType(MimeTypes.APPLICATION_M3U8).build()
            instance.setMediaItem(item, (playback.positionSeconds * 1_000).toLong().coerceAtLeast(0))
            instance.prepare()
            instance.play()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            playbackError = "Could not start playback. Try again."
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        TextButton(onClick = close) { Text("Back to title") }
        playbackError?.let { message ->
            Text(message, modifier = Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { retry++ }) { Text("Retry") }
        }
        AndroidView(
            factory = { PlayerView(it) },
            update = { it.player = player },
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}
