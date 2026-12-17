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
import quay.player.PlayAction
import quay.player.PlaybackStatus
import quay.player.playbackStatus
import quay.ui.shared.tmdbArtworkUrl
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

    /** Fetching the stream, before the player has it; from then on the player's own state says. */
    private var opening by mutableStateOf(true)

    /**
     * Whether play is wanted: it starts playing on its own, and a pause (from the screen, Connect or a media
     * control) while the stream opens holds; [load] applies it when it prepares the item.
     */
    private var wantsPlay by mutableStateOf(true)

    /** The player's state as of its last event, mirrored so Compose sees [status] change. */
    private var flags by mutableStateOf(PlayerFlags(player))

    /**
     * What playback does, from the shared model every platform uses: the screen's controls, the Connect report
     * and the media session read it. Its phase follows player events; its position is read on each call.
     */
    val status: PlaybackStatus
        get() {
            val flags = flags
            return playbackStatus(
                opening = opening,
                failed = error != null,
                ended = flags.state == Player.STATE_ENDED,
                // Idle after the stream opened means the item is not prepared yet: still loading.
                buffering = flags.state == Player.STATE_BUFFERING || flags.state == Player.STATE_IDLE,
                playWhenReady = if (opening) wantsPlay else flags.playWhenReady,
                positionMs = player.currentPosition,
                durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L,
                suppressed = flags.state == Player.STATE_READY && !flags.isPlaying,
            )
        }

    val loading: Boolean get() = status.loading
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
                if (status.playing) savePosition()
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
        opening = true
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
                    .setMediaMetadata(metadata())
                    .build()
                player.setMediaItem(item, startingPosition)
                loaded = true
                player.playWhenReady = wantsPlay
                player.prepare()
                opening = false
            } catch (cancelled: CancellationException) {
                // A newer load took over; it says when it opened.
                throw cancelled
            } catch (_: Exception) {
                error = "Could not start playback."
                opening = false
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
        val playback = app.phoneAuth.startPlayback(slot.videoId, slot.profileId)
        val session = PhoneDownloads.streamCache.open(slot.videoId, playback.streamUrl) {
            app.phoneAuth.startPlayback(slot.videoId, slot.profileId).streamUrl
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

    /**
     * What the media notification, the lock screen and a Cast receiver show: the episode (or the film) over the
     * show's name, and the episode still or the title's backdrop.
     */
    private suspend fun metadata(): MediaMetadata {
        val artwork = if (trailer) {
            null
        } else {
            withContext(Dispatchers.IO) {
                val row = runCatching {
                    store.session.database.titlesQueries.selectVideoById(slot.videoId).awaitAsOneOrNull()
                }.getOrNull()
                tmdbArtworkUrl(row?.still, "w780") ?: tmdbArtworkUrl(row?.backdrop, "w780")
            }
        }
        return MediaMetadata.Builder()
            .setTitle(episode ?: title)
            .setDisplayTitle(episode ?: title)
            .setArtist(title.takeIf { episode != null })
            .setSubtitle(title)
            .setArtworkUri(artwork?.let(Uri::parse))
            .setMediaType(if (episode != null) MediaMetadata.MEDIA_TYPE_TV_SHOW else MediaMetadata.MEDIA_TYPE_MOVIE)
            .build()
    }

    override fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_ENDED) savePosition()
    }

    /** Pauses when play is wanted (even while it loads), plays otherwise; what every play/pause control does. */
    fun togglePlay() {
        if (status.showsPause) pause() else play()
    }

    /** Plays, from the start when it played to the end; does nothing while play is already wanted. */
    fun play() {
        val action = status.onPlay
        if (action == PlayAction.NONE) return
        wantsPlay = true
        if (action == PlayAction.RESTART) player.seekTo(0)
        player.play()
    }

    fun pause() {
        wantsPlay = false
        player.pause()
    }

    fun seekToFraction(fraction: Float) {
        pendingSeekFraction = fraction.coerceIn(0f, 1f)
        applyPendingSeek()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        flags = PlayerFlags(player)
        // A media control can pause or play the player directly, while the stream opens too.
        if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED)) wantsPlay = player.playWhenReady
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
                    slot.profileId,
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

    /** What [status] takes from the player besides its position. */
    private data class PlayerFlags(val state: Int, val playWhenReady: Boolean, val isPlaying: Boolean) {
        constructor(player: Player) : this(player.playbackState, player.playWhenReady, player.isPlaying)
    }

    private companion object {
        /** Shared so the visitor ID YouTube hands out is reused across trailers. */
        val youtube = YouTubeStreamResolver()

        fun Double.millis(): Long = (this * 1_000).toLong().coerceAtLeast(0)
    }
}
