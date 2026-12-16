package io.github.bierdav.quay

import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
import quay.data.download.StreamHold
import quay.data.download.StreamSession
import quay.data.model.EpisodeId
import quay.data.model.MarkerSource
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.youtube.YouTubeStreamResolver
import kotlin.math.roundToLong
import kotlin.time.Clock
import kotlin.time.Instant
import quay.api.generated.models.IntroInterval as IntroRequest

internal data class IntroInterval(val startMs: Long, val endMs: Long, val manual: Boolean) {
    fun contains(position: Long): Boolean = position in startMs until endMs
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class PhonePlayback(
    private val app: QuayApplication,
    private val store: ProfileSyncStore,
    internal val slot: PlaybackSlot,
    val title: String,
    val episode: String?,
    private val scope: CoroutineScope,
    /** Where to start instead of the saved position: set when playback moved here from another device. */
    private val startPositionSeconds: Double? = null,
) : Player.Listener {
    /** The phone's own player; [player] hands playback to it whenever no Cast session runs. */
    private val localPlayer: ExoPlayer = ExoPlayer.Builder(app)
        // Streams from the server go through the stream cache while [cacheSession] is open.
        .setMediaSourceFactory(DefaultMediaSourceFactory(StreamCacheDataSource.Factory(DefaultDataSource.Factory(app))))
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBackBuffer(30_000, true)
                .build(),
        )
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
        }

    /** What the screen, the media session and the notification control: the phone, or a Cast device. */
    val player: Player = PhoneCast.player(app, localPlayer).apply { addListener(this@PhonePlayback) }

    /** Whether the video plays on a Cast device rather than on the phone. */
    val isCasting: Boolean get() = player.deviceInfo.playbackType == DeviceInfo.PLAYBACK_TYPE_REMOTE

    /** Whether the stream comes from the server, which a Cast device can play too; downloads cannot be cast. */
    var castable by mutableStateOf(false)
        private set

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
    var pendingSeekFraction by mutableStateOf<Float?>(null)
        private set

    private val sends = Channel<Position>(Channel.CONFLATED)
    private val profile = store.profileId
    private val titleId = TitleId(slot.titleId)
    private val episodeId = slot.episodeId?.let(::EpisodeId)
    private var lastSave: Position? = null
    private var startingPosition = 0L
    private var loaded = false
    private var watched = false
    private var loadJob: Job? = null

    /** Pauses offline downloads while this player streams from the server. */
    private var streamHold: StreamHold? = null

    /** Keeps what this player streams on disk and fetches ahead of it; see [PhoneDownloads.streamCache]. */
    private var cacheSession: StreamSession? = null

    /** A YouTube trailer: it neither resumes nor saves progress, and has no intro to mark. */
    val trailer: Boolean get() = slot.trailer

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
        scope.launch {
            while (isActive) {
                cacheSession?.position(localPlayer.currentPosition / 1_000.0)
                delay(1_000)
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
                val source = openSource()
                castable = source.castable
                val saved = if (trailer) {
                    null
                } else {
                    withContext(Dispatchers.IO) {
                        store.session.database.progressQueries.selectSlot(profile.value, slot.titleId, slot.episodeId)
                            .awaitAsOneOrNull()
                    }
                }
                watched = watched || saved?.watched == true
                val localPosition = saved?.position_seconds?.millis()
                val handedOver = startPositionSeconds?.millis()
                startingPosition = retryPosition ?: handedOver ?: localPosition ?: source.serverPosition?.millis() ?: 0L
                val savedDuration = saved?.duration_seconds?.millis()
                val fresh = retryPosition == null && handedOver == null
                if (fresh && savedDuration != null && startingPosition >= savedDuration - 1_000) {
                    startingPosition = 0L
                }
                val item = MediaItem.Builder()
                    .setMediaId(slot.videoId)
                    .setUri(source.uri)
                    .setMimeType(source.mimeType)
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

    /**
     * Where the video plays from: a download, the server's stream, or for a trailer YouTube itself, which the
     * phone resolves on its own because YouTube's stream URLs only work from the address that asked for them.
     */
    private suspend fun openSource(): Source {
        streamHold?.release()
        streamHold = null
        cacheSession?.close()
        cacheSession = null
        if (trailer) {
            streamHold = PhoneDownloads.gate.holdForStream()
            val stream = youtube.resolve(slot.videoId)
            val type = if (stream.hls) MimeTypes.APPLICATION_M3U8 else MimeTypes.VIDEO_MP4
            return Source(Uri.parse(stream.url), type, serverPosition = null, castable = false)
        }
        val localUri = PhoneDownloads.localPlaylistUri(slot.videoId)
        if (localUri != null) {
            return Source(localUri, MimeTypes.APPLICATION_M3U8, serverPosition = null, castable = false)
        }
        streamHold = PhoneDownloads.gate.holdForStream()
        val playback = app.phoneAuth.startPlayback(slot.videoId)
        val session = PhoneDownloads.streamCache.open(slot.videoId, playback.streamUrl) {
            app.phoneAuth.startPlayback(slot.videoId).streamUrl
        }
        cacheSession = session
        // A package the cache cannot read plays straight from the server.
        if (!session.awaitReady()) {
            session.close()
            cacheSession = null
        }
        val uri = Uri.parse(playback.streamUrl)
        return Source(uri, MimeTypes.APPLICATION_M3U8, playback.positionSeconds, castable = true)
    }

    private class Source(val uri: Uri, val mimeType: String, val serverPosition: Double?, val castable: Boolean)

    override fun onPlaybackStateChanged(state: Int) {
        loading = state == Player.STATE_BUFFERING
        if (state == Player.STATE_ENDED) savePosition()
    }

    fun seekToFraction(fraction: Float) {
        pendingSeekFraction = fraction.coerceIn(0f, 1f)
        applyPendingSeek()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            applyPendingSeek()
        }
    }

    private fun applyPendingSeek() {
        val fraction = pendingSeekFraction ?: return
        val duration = player.duration
        if (!loaded || duration <= 0 || !player.isCurrentMediaItemSeekable) return
        pendingSeekFraction = null
        player.seekTo((duration * fraction.toDouble()).roundToLong())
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

    fun cancelIntro() {
        introStart = null
        introMessage = null
    }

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
        if (trailer) return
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
        streamHold?.release()
        streamHold = null
        cacheSession?.close()
        cacheSession = null
        savePosition()
        sends.close()
        player.removeListener(this)
        player.release()
    }

    private data class Position(val seconds: Double, val duration: Double, val watched: Boolean, val at: Instant)

    private companion object {
        /** Shared so the visitor ID YouTube hands out is reused across trailers. */
        val youtube = YouTubeStreamResolver()

        fun Double.millis(): Long = (this * 1_000).toLong().coerceAtLeast(0)
    }
}
