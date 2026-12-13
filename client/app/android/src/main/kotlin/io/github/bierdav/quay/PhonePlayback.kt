package io.github.bierdav.quay

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.model.EpisodeId
import quay.data.model.MarkerSource
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import kotlin.time.Clock
import kotlin.time.Instant
import quay.api.generated.models.IntroInterval as IntroRequest

internal data class IntroInterval(val startMs: Long, val endMs: Long, val manual: Boolean) {
    fun contains(position: Long): Boolean = position in startMs until endMs
}

internal class PhonePlayback(
    private val app: QuayApplication,
    private val store: ProfileSyncStore,
    private val slot: PlaybackSlot,
    val title: String,
    val episode: String?,
    private val scope: CoroutineScope,
) : Player.Listener {
    val player: ExoPlayer = ExoPlayer.Builder(app)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
            addListener(this@PhonePlayback)
        }

    val intro = store.session.database.markersQueries.selectIntro(slot.videoId)
        .asFlow()
        .mapToOneOrNull(Dispatchers.IO)
        .map { marker ->
            marker?.let {
                IntroInterval(it.start_seconds.millis(), it.end_seconds.millis(), it.source == MarkerSource.MANUAL)
            }
        }

    var error by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var tracks by mutableStateOf(Tracks.EMPTY)
        private set
    var introStart by mutableStateOf<Long?>(null)
        private set
    var introOverride by mutableStateOf<IntroInterval?>(null)
        private set
    var introMessage by mutableStateOf<String?>(null)
        private set
    var introSaving by mutableStateOf(false)
        private set
    var ignoreSyncedManualIntro by mutableStateOf(false)
        private set

    val canEnterPip: Boolean
        get() = !loading && error == null && player.playbackState in setOf(Player.STATE_READY, Player.STATE_BUFFERING)

    private val sends = Channel<Position>(Channel.CONFLATED)
    private val profile = store.profileId
    private val titleId = TitleId(slot.titleId)
    private val episodeId = slot.episodeId?.let(::EpisodeId)
    private var lastSave: Position? = null
    private var startingPosition = 0L
    private var loaded = false
    private var watched = false
    private var loadJob: Job? = null

    init {
        app.appScope.launch {
            val repository = OfflineFirstProgressRepository(store.session.database)
            for (position in sends) {
                try {
                    repository.saveProgress(
                        profile,
                        titleId,
                        episodeId,
                        position.seconds,
                        position.duration,
                        position.watched,
                        position.at,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Log.w("QuayPlayback", "Could not save playback position")
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(10_000)
                if (player.isPlaying) savePosition()
            }
        }
    }

    fun load() {
        loadJob?.cancel()
        val retryPosition = player.currentPosition.takeIf { loaded }
        loaded = false
        loading = true
        error = null
        loadJob = scope.launch {
            try {
                val playback = app.phoneAuth.startPlayback(slot.videoId)
                val saved = withContext(Dispatchers.IO) {
                    store.session.database.progressQueries.selectSlot(profile.value, slot.titleId, slot.episodeId)
                        .awaitAsOneOrNull()
                }
                watched = watched || saved?.watched == true
                val localPosition = saved?.position_seconds?.millis()
                startingPosition = retryPosition ?: localPosition ?: playback.positionSeconds.millis()
                val savedDuration = saved?.duration_seconds?.millis()
                if (retryPosition == null && savedDuration != null && startingPosition >= savedDuration - 1_000) {
                    startingPosition = 0L
                }
                val item = MediaItem.Builder()
                    .setMediaId(slot.videoId)
                    .setUri(playback.streamUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(episode ?: title).setSubtitle(title).build())
                    .build()
                player.setMediaItem(item, startingPosition)
                loaded = true
                player.prepare()
                player.play()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "Could not start playback."
                loading = false
            }
        }
    }

    override fun onPlaybackStateChanged(state: Int) {
        loading = state == Player.STATE_BUFFERING
        if (state == Player.STATE_ENDED) savePosition()
    }

    override fun onPlayerError(error: PlaybackException) {
        this.error = "Playback stopped."
        loading = false
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying) savePosition()
    }

    override fun onTracksChanged(tracks: Tracks) {
        this.tracks = tracks
    }

    fun markIntroStart() {
        introStart = player.currentPosition
        introMessage = "Seek to the end of the intro, then mark the end."
    }

    fun markIntroEnd() {
        val start = introStart ?: return
        val end = player.currentPosition
        if (end <= start || end >= player.duration) {
            introMessage = "Choose an end after the start and before the video ends."
            return
        }
        saveIntro(IntroInterval(start, end, manual = true))
    }

    fun clearIntro() = saveIntro(null)

    private fun saveIntro(interval: IntroInterval?) {
        if (introSaving) return
        introSaving = true
        introMessage = null
        scope.launch {
            try {
                app.phoneAuth.setIntro(
                    slot.videoId,
                    interval?.let {
                        IntroRequest(
                            it.startMs / 1_000.0,
                            it.endMs / 1_000.0,
                        )
                    },
                )
                introOverride = interval
                ignoreSyncedManualIntro = interval == null
                introStart = null
                introMessage = if (interval == null) "Custom intro removed." else "Intro saved."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                introMessage = "Could not save the intro. Try again."
            } finally {
                introSaving = false
            }
        }
    }

    fun savePosition() {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        val position = player.currentPosition.coerceIn(0, duration)
        if (!loaded || (lastSave == null && position == startingPosition)) return
        watched = watched || position >= duration * 0.9
        val snapshot = Position(position / 1_000.0, duration / 1_000.0, watched, Clock.System.now())
        if (lastSave?.seconds == snapshot.seconds && lastSave?.watched == snapshot.watched) return
        if (sends.trySend(snapshot).isSuccess) lastSave = snapshot
    }

    fun close() {
        loadJob?.cancel()
        savePosition()
        sends.close()
        player.removeListener(this)
        player.release()
    }

    private data class Position(val seconds: Double, val duration: Double, val watched: Boolean, val at: Instant)

    private companion object {
        fun Double.millis(): Long = (this * 1_000).toLong().coerceAtLeast(0)
    }
}
