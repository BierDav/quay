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
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToOneOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.db.Progress
import quay.data.download.StreamHold
import quay.data.download.StreamSession
import quay.data.download.StreamUrl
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
    internal val store: ProfileSyncStore,
    internal val slot: PlaybackSlot,
    val title: String,
    val episode: String?,
    hostScope: CoroutineScope,
    /** Where to start instead of the saved position: set when playback moved here from another device. */
    private val startPositionSeconds: Double? = null,
    /** The player the previous episode's session loaded for this one ([preload]); it plays from where it waits. */
    private var handedOver: PhonePreload? = null,
) : Player.Listener {
    /** This session's work, which [close] ends: the activity plays on with the next episode's session. */
    private val scope = CoroutineScope(hostScope.coroutineContext + Job(hostScope.coroutineContext[Job]))

    /** The phone's own player; [player] hands playback to it whenever no Cast session runs. */
    private val localPlayer: ExoPlayer = handedOver?.player ?: phoneExoPlayer(app)

    /** The next episode's player while it loads ahead ([preload]), until [takePreload] hands it on or it is let go. */
    private var preloaded: PhonePreload? = null
    private var preloadJob: Job? = null

    /**
     * What the screen, the media session and the notification control: the phone, or a Cast device; for a video
     * still being made, with the whole video's duration and seeks kept within what exists.
     */
    private val livePlayer = LivePackagePlayer(PhoneCast.player(app, localPlayer))
    val player: Player = livePlayer.apply { addListener(this@PhonePlayback) }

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
        val ready = handedOver.also { handedOver = null }
        if (ready != null && retryPosition == null && ready.player.playerError == null) {
            takeOver(ready)
            return
        }
        // A preload that failed opens again the usual way, in the same player.
        ready?.source?.release()
        loadJob = scope.launch {
            try {
                releaseSource()
                val source = openSource(slot)
                streamHold = source.hold
                cacheSession = source.cache
                castable = source.castable
                livePlayer.fullDurationMs = source.liveDurationMs
                val saved = savedProgress(slot)
                watched = watched || saved?.watched == true
                startingPosition = retryPosition ?: startPositionSeconds?.millis()
                    ?: freshStart(saved, source.serverPosition)
                val item = mediaItem(slot, source, metadata(slot, title, episode))
                player.setMediaItem(item, LivePackagePlayer.startPositionMs(item, startingPosition))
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

    /** What this profile last saved for [slot]; none for a trailer. */
    private suspend fun savedProgress(slot: PlaybackSlot): Progress? = if (slot.trailer) {
        null
    } else {
        withContext(Dispatchers.IO) {
            store.session.database.progressQueries.selectSlot(profile.value, slot.titleId, slot.episodeId)
                .awaitAsOneOrNull()
        }
    }

    /** Where a video starts afresh: where it was [saved], else where the [server] saw it, else at the start. */
    private fun freshStart(saved: Progress?, server: Double?): Long {
        val position = saved?.position_seconds?.millis() ?: server?.millis() ?: 0L
        val duration = saved?.duration_seconds?.millis()
        // Watched to the very end, it starts over.
        return if (duration != null && position >= duration - 1_000) 0L else position
    }

    /** Plays [ready], which the previous episode's session opened and prepared for this one. */
    private fun takeOver(ready: PhonePreload) {
        streamHold = ready.source.hold
        cacheSession = ready.source.cache
        castable = ready.source.castable
        livePlayer.fullDurationMs = ready.source.liveDurationMs
        watched = ready.watched
        startingPosition = ready.startMs
        loaded = true
        opening = false
        // What it learned while it waited came before this session listened.
        flags = PlayerFlags(player)
        tracks = player.currentTracks
        player.playWhenReady = wantsPlay
    }

    private fun releaseSource() {
        streamHold?.release()
        streamHold = null
        cacheSession?.close()
        cacheSession = null
    }

    /**
     * Opens [next] in a second player, prepared and paused where it will start, so it buffers while this one plays
     * on. Not while casting: the Cast device loads the next episode itself. [takePreload] hands it on.
     */
    fun preload(next: PlaybackSlot, nextTitle: String, nextEpisode: String?) {
        if (trailer || next.trailer || isCasting) return
        if (preloaded?.videoId == next.videoId || preloadJob?.isActive == true) return
        preloaded?.release()
        preloaded = null
        preloadJob = scope.launch {
            var source: Source? = null
            var nextPlayer: ExoPlayer? = null
            try {
                source = openSource(next)
                val saved = savedProgress(next)
                val start = freshStart(saved, source.serverPosition)
                val item = mediaItem(next, source, metadata(next, nextTitle, nextEpisode))
                nextPlayer = phoneExoPlayer(app).apply {
                    volume = localPlayer.volume
                    setMediaItem(item, LivePackagePlayer.startPositionMs(item, start))
                    playWhenReady = false
                    prepare()
                }
                preloaded = PhonePreload(next.videoId, nextPlayer, source, start, saved?.watched == true)
            } catch (cancelled: CancellationException) {
                nextPlayer?.release()
                source?.release()
                throw cancelled
            } catch (_: Exception) {
                // The next episode opens the usual way instead.
                nextPlayer?.release()
                source?.release()
            }
        }
    }

    /** The player [preload]ed for [videoId], which the caller owns from now on; null when it is not ready. */
    fun takePreload(videoId: String): PhonePreload? {
        preloadJob?.cancel()
        return preloaded?.takeIf { it.videoId == videoId }?.also { preloaded = null }
    }

    /**
     * Where [slot]'s video plays from: a download, the server's stream, or for a trailer YouTube itself, which the
     * phone resolves on its own because YouTube's stream URLs only work from the address that asked for them. The
     * source holds what it opened until [Source.release].
     */
    private suspend fun openSource(slot: PlaybackSlot): Source {
        if (slot.trailer) {
            val hold = PhoneDownloads.gate.holdForStream()
            val stream = runCatching { youtube.resolve(slot.videoId) }.onFailure { hold.release() }.getOrThrow()
            val type = if (stream.hls) MimeTypes.APPLICATION_M3U8 else MimeTypes.VIDEO_MP4
            return Source(Uri.parse(stream.url), type, serverPosition = null, castable = false, hold = hold)
        }
        val localUri = PhoneDownloads.localPlaylistUri(slot.videoId)
        if (localUri != null) {
            return Source(localUri, MimeTypes.APPLICATION_M3U8, serverPosition = null, castable = false)
        }
        val hold = PhoneDownloads.gate.holdForStream()
        var session: StreamSession? = null
        var opened = false
        try {
            val playback = app.phoneAuth.startPlayback(slot.videoId, slot.profileId)
            session = PhoneDownloads.streamCache.open(slot.videoId, playback.streamUrl, playback.packageId) {
                app.phoneAuth.startPlayback(slot.videoId, slot.profileId).let { StreamUrl(it.streamUrl, it.packageId) }
            }
            // A package the cache cannot read plays straight from the server.
            if (!session.awaitReady()) {
                session.close()
                session = null
            }
            val uri = Uri.parse(playback.streamUrl)
            opened = true
            // A video still being made plays as it grows, but is not cast: a receiver would play it as live TV.
            val live = playback.live == true
            return Source(
                uri,
                MimeTypes.APPLICATION_M3U8,
                playback.positionSeconds,
                castable = !live,
                hold,
                session,
                liveDurationMs = if (live) playback.durationSeconds?.millis() ?: 0L else null,
            )
        } finally {
            if (!opened) {
                session?.close()
                hold.release()
            }
        }
    }

    /**
     * What the media notification, the lock screen and a Cast receiver show: the episode (or the film) over the
     * show's name, and the episode still or the title's backdrop.
     */
    private suspend fun metadata(slot: PlaybackSlot, title: String, episode: String?): MediaMetadata {
        val artwork = if (slot.trailer) {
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

    fun savePosition(finished: Boolean = false) {
        if (trailer) return
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        val position = player.currentPosition.coerceIn(0, duration)
        // Still where it resumed, it has nothing new to save, unless it is left for the next episode.
        val unmoved = lastSave == null && position == startingPosition
        if (!loaded || (unmoved && !finished)) return
        watched = watched || position >= duration * 0.9
        val snapshot = Position(position / 1_000.0, duration / 1_000.0, watched, Clock.System.now())
        if (lastSave?.seconds == snapshot.seconds && lastSave?.watched == snapshot.watched) return
        if (sends.trySend(snapshot).isSuccess) lastSave = snapshot
    }

    fun close() {
        loadJob?.cancel()
        preloadJob?.cancel()
        preloaded?.release()
        preloaded = null
        // Its player is this session's own, released below.
        handedOver?.source?.release()
        handedOver = null
        releaseSource()
        savePosition()
        sends.close()
        scope.cancel()
        player.removeListener(this)
        player.release()
    }

    /** Left from its credits for the next episode: it counts as watched, however early its credits start. */
    fun finish() {
        if (!loaded) return
        watched = true
        savePosition(finished = true)
    }

    private data class Position(val seconds: Double, val duration: Double, val watched: Boolean, val at: Instant)

    private fun mediaItem(slot: PlaybackSlot, source: Source, metadata: MediaMetadata): MediaItem = MediaItem.Builder()
        .setMediaId(slot.videoId)
        .setUri(source.uri)
        .setMimeType(source.mimeType)
        .setMediaMetadata(metadata)
        .apply { if (source.liveDurationMs != null) setLiveConfiguration(LivePackagePlayer.LIVE_CONFIGURATION) }
        .build()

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

/**
 * Where a video plays from, and what it holds open for it ([hold], [cache]) until [release]. [liveDurationMs] is
 * set for a video whose package is still being made: how long the whole video is (0 when unknown).
 */
internal class Source(
    val uri: Uri,
    val mimeType: String,
    val serverPosition: Double?,
    val castable: Boolean,
    val hold: StreamHold? = null,
    val cache: StreamSession? = null,
    val liveDurationMs: Long? = null,
) {
    fun release() {
        cache?.close()
        hold?.release()
    }
}

/**
 * A player opened ahead for the episode that follows ([videoId]), prepared and paused where it will start
 * ([startMs]) so it buffers; [PhonePlayback.takePreload] hands it to that episode's session.
 */
internal class PhonePreload(
    val videoId: String,
    val player: ExoPlayer,
    val source: Source,
    val startMs: Long,
    val watched: Boolean,
) {
    fun release() {
        player.release()
        source.release()
    }
}

/** The phone's own ExoPlayer: streams from the server go through the stream cache while one of its sessions is open. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun phoneExoPlayer(app: QuayApplication): ExoPlayer = ExoPlayer.Builder(app)
    .setMediaSourceFactory(LivePackageMediaSourceFactory(StreamCacheDataSource.Factory(DefaultDataSource.Factory(app))))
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
