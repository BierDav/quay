package io.github.bierdav.quay

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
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
import quay.data.db.WatchProgress
import quay.data.download.StreamHold
import quay.data.download.StreamSession
import quay.data.download.StreamUrl
import quay.data.model.EpisodeId
import quay.data.model.Resolution
import quay.data.model.TitleId
import quay.data.model.VideoDetail
import quay.data.model.VideoId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.data.video.VideoThumbnails
import quay.player.PlayAction
import quay.player.PlaybackFailure
import quay.player.PlaybackReading
import quay.player.PlaybackRecovery
import quay.player.PlaybackReports
import quay.player.PlaybackStatus
import quay.player.PlaybackSubject
import quay.player.StallCause
import quay.player.playbackFailureOf
import quay.player.playbackFailureOfStatus
import quay.player.playbackStatus
import quay.ui.player.PlayerPlayback
import quay.ui.player.PlayerPreview
import quay.ui.player.PlayerTrack
import quay.ui.player.PlayerTrackKind
import quay.ui.player.usageAction
import quay.ui.player.usageDetails
import quay.ui.shared.tmdbArtworkUrl
import quay.youtube.YouTubeStreamResolver
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@androidx.annotation.OptIn(UnstableApi::class)
internal class PhonePlayback(
    private val app: QuayApplication,
    internal val store: ProfileSyncStore,
    internal val slot: PlaybackSlot,
    override val title: String,
    override val episode: String?,
    hostScope: CoroutineScope,
    /** Where to start instead of the saved position: set when playback moved here from another device. */
    private val startPositionSeconds: Double? = null,
    /** The player the previous episode's session loaded for this one ([preload]); it plays from where it waits. */
    private var handedOver: PhonePreload? = null,
    /** Opens paused: the app reopened a player that was paused, or that it quit long ago. */
    startPaused: Boolean = false,
    /** When the user asked for the video: an activity of its own takes a moment to open. */
    askedAt: TimeMark = TimeSource.Monotonic.markNow(),
) : Player.Listener,
    PlayerPlayback {
    /** This session's work, which [close] ends: the activity plays on with the next episode's session. */
    private val scope = CoroutineScope(hostScope.coroutineContext + Job(hostScope.coroutineContext[Job]))

    /** The phone's own player; [player] hands playback to it whenever no Cast session runs. */
    private val localPlayer: ExoPlayer = handedOver?.player ?: phoneExoPlayer(app)
    private val prefetchResolution: Resolution?
        get() = resolution ?: (localPlayer.trackSelector as StreamTrackSelector).video.prefetch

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

    /** The local video is playing or waiting for media with playback requested, so it floats when the viewer leaves. */
    val floatsOnLeave: Boolean
        get() = !isCasting && player.run {
            isPlaying || (playWhenReady && playbackState == Player.STATE_BUFFERING)
        }

    /** Whether the stream comes from the server, which a Cast device can play too; downloads cannot be cast. */
    var castable by mutableStateOf(false)
        private set

    /**
     * Tries the stream again after it failed, from where it stood and with a new link, for as long as the player is
     * open: an error never closes it.
     */
    private val recovery = PlaybackRecovery(scope) { resume -> open(resume) }

    override val error: String? get() = recovery.failure?.message
    override val retryAtMs: Long? get() = recovery.nextRetryAtMs

    /** Fetching the stream, before the player has it; from then on the player's own state says. */
    private var opening by mutableStateOf(true)

    /**
     * Whether play is wanted: it starts playing on its own, and a pause (from the screen, Connect or a media
     * control) while the stream opens holds; [load] applies it when it prepares the item.
     */
    private var wantsPlay by mutableStateOf(!startPaused)

    /** The player's state as of its last event, mirrored so Compose sees [status] change. */
    private var flags by mutableStateOf(PlayerFlags(player))

    /**
     * What playback does, from the shared model every platform uses: the screen's controls, the Connect report
     * and the media session read it. Its phase follows player events; its position is read on each call.
     */
    override val status: PlaybackStatus
        get() {
            val flags = flags
            val failing = recovery.failing
            return playbackStatus(
                opening = opening,
                failed = failing,
                ended = flags.state == Player.STATE_ENDED,
                // Idle after the stream opened means the item is not prepared yet: still loading.
                buffering = flags.state == Player.STATE_BUFFERING || flags.state == Player.STATE_IDLE,
                playWhenReady = if (opening || failing) wantsPlay else flags.playWhenReady,
                positionMs = recovery.resumeMs ?: player.currentPosition,
                durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L,
                suppressed = flags.state == Player.STATE_READY && !flags.isPlaying,
            )
        }

    /** The player's tracks as of its last report, and which the profile chose; see [tracks]. */
    private var playerTracks by mutableStateOf(Tracks.EMPTY)
    private val selection = PhoneTrackSelection(player) { reports.asked(StallCause.TRACK) }

    override var resolutions by mutableStateOf(emptyList<Resolution>())
        private set
    override val resolution: Resolution? get() = selection.resolution

    /** Where a seek asked for before the video could seek goes, once it can. */
    private var pendingSeekMs: Long? = null

    /**
     * Where a growing package was opened to start, until the player knows what exists of it: ExoPlayer starts
     * wherever asked, even past what exists, and would wait there until the package grows that far.
     */
    private var restoreMs: Long? = null

    // The player's position is no state Compose can watch; [sample] copies it a few times a second.
    override var positionMs by mutableLongStateOf(0L)
        private set
    override var durationMs by mutableLongStateOf(0L)
        private set
    override var loadedMs by mutableStateOf<List<LongRange>>(emptyList())
        private set

    /**
     * What the stream cache holds of the video, as [loadedMs] shows it; null until a [cacheSession] said. It stays
     * while playback opens the video again, as what is on disk stays too.
     */
    private var cachedMs: List<LongRange>? = null

    /** Whether the video plays from a finished download, all of it on disk. */
    private var downloaded = false

    override var thumbnails by mutableStateOf<VideoThumbnails?>(null)
        private set

    /** The video's size, for the screen's zoom and the ambient glow. */
    var videoSize by mutableStateOf(player.videoSize)
        private set

    /** Whether a frame of this video has shown since it opened; a try after an error keeps what it showed. */
    private var rendered by mutableStateOf(false)

    override val showsVideo: Boolean get() = rendered

    override val aspect: Float?
        get() = videoSize.takeIf { it.width > 0 && it.height > 0 }
            ?.let { it.width * it.pixelWidthHeightRatio / it.height }

    private var speedState by mutableFloatStateOf(player.playbackParameters.speed)
    override var speed: Float
        get() = speedState
        set(value) {
            if (value != speedState) reports.acted("speed", value.toString())
            player.setPlaybackSpeed(value)
            speedState = value
            limitSound()
        }

    private val audio = app.getSystemService(AudioManager::class.java)
    private val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    /**
     * The phone's media volume, which the edge swipe and the volume buttons set too: a mute from the keyboard comes
     * undone when either raises it, where the player's own gain would have stayed silent. A change moves at least one
     * of the stream's steps.
     */
    override var volume: Float
        get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume
        set(value) {
            val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val shown = current.toFloat() / maxVolume
            var target = (value.coerceIn(0f, 1f) * maxVolume).roundToInt()
            if (target == current && value != shown) target += if (value > shown) 1 else -1
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target.coerceIn(0, maxVolume), 0) }
        }

    private val sends = Channel<Position>(Channel.CONFLATED)
    private val profile = store.profileId
    private val titleId = TitleId(slot.titleId)
    private val episodeId = slot.episodeId?.let(::EpisodeId)
    private var lastSave: Position? = null
    private var requestedStartMs = 0L
    private var startingPosition = 0L
    private var loaded = false
    private var watched = false
    private var loadJob: Job? = null

    /** Pauses offline downloads while this player streams from the server. */
    private var streamHold: StreamHold? = null

    /** Keeps what this player streams on disk and fetches ahead of it; see [PhoneDownloads.streamCache]. */
    private var cacheSession: StreamSession? = null
        set(value) {
            field = value
            value?.fetchVideo(!soundOnly)
            value?.fetchResolution(prefetchResolution)
        }

    /** Whether only the sound plays, as with the screen off; see [playSoundOnly]. */
    val soundOnly: Boolean get() = selection.soundOnly

    /** A YouTube trailer: it neither resumes nor saves progress, and has nothing to skip. */
    override val trailer: Boolean get() = slot.trailer

    /** Tells telemetry how long the stream takes to start, and of every stall and failure after. */
    private val reports = PlaybackReports(
        PlaybackSubject(
            slot.videoId,
            title,
            episode,
            slot.trailer,
            handedOver != null,
            downloaded = { downloaded },
            titleId = slot.titleId,
            profileId = slot.profileId,
        ),
        askedAt,
        { positionMs },
        { recovery.failing },
        { durationMs },
        ::playingDetails,
    )

    /** What is known of the video's file, for [reports] and [hdr]. */
    private var stored by mutableStateOf<VideoDetail?>(null)

    /** Whether the video's file is HDR; false until the database said. */
    val hdr: Boolean get() = stored?.video?.hdr == true

    /** What plays now and over which network. A Cast device doesn't say what it shows. */
    private fun playingDetails(): Map<String, Any> = buildMap {
        putAll(usageDetails(stored, videoSize.width, videoSize.height, speed))
        put("cast", isCasting)
        if (isCasting) return@buildMap
        localPlayer.videoFormat?.bitrate?.takeIf { it > 0 }?.let { put("video.bitrate", it) }
        app.networkType()?.let { put("network", it) }
    }

    /** Whether the current position is known, including where playback stood before a retry opened. */
    val canSavePlayer: Boolean get() = loaded || recovery.resumeMs != null

    init {
        // Asked to play from the start, not only once the stream is open: a media control's pause meanwhile changes it
        // and so isn't lost.
        if (handedOver == null) localPlayer.playWhenReady = wantsPlay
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
        if (!trailer) scope.launch { stored = video(slot) }
        reports.follow(scope) {
            // A Cast device shows the picture itself, and with the screen off there is none to show.
            val shown = rendered || isCasting || soundOnly
            PlaybackReading(status.phase, status.playWhenReady, shown, livePlayer.atLiveEdge)
        }
        scope.launch { PhoneDownloads.slowConnection.collect { limitSound() } }
        scope.launch {
            while (isActive) {
                delay(10_000)
                if (status.playing) savePosition()
            }
        }
        scope.launch {
            while (isActive) {
                cacheSession?.position(localPlayer.currentPosition / 1_000.0)
                cacheSession?.fetchResolution(prefetchResolution)
                delay(1_000)
            }
        }
        scope.launch {
            while (isActive) {
                val session = cacheSession
                val cached = session?.let { withContext(Dispatchers.IO) { it.cachedSeconds() } }
                // A session replaced meanwhile says nothing of the video that plays now.
                if (session != null && session === cacheSession) {
                    cachedMs = cached?.map { (it.start * 1_000).toLong()..(it.endInclusive * 1_000).toLong() }
                }
                delay(CACHED_SAMPLE_MS)
            }
        }
        scope.launch {
            while (isActive) {
                sample()
                delay(SAMPLE_MS)
            }
        }
    }

    /** Copies where the player stands into Compose state. */
    private fun sample() {
        // The length stays known while the stream fails and opens again.
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: durationMs
        durationMs = duration
        // While it fails, where it stopped (or was seeked to since), not wherever the idle player stands.
        val failedAt = recovery.resumeMs?.takeIf { recovery.failing }
        positionMs = (failedAt ?: player.currentPosition).coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        // All that is on disk, so it neither shrinks to the playhead on a seek nor waits for the player to buffer;
        // a Cast device buffers on its own.
        val cached = cachedMs?.takeIf { !isCasting }
        loadedMs = when {
            duration <= 0 -> emptyList()
            downloaded && !isCasting -> listOf(0L..duration)
            cached != null -> cached
            failedAt == null -> listOf(positionMs..player.bufferedPosition)
            else -> emptyList()
        }
    }

    override fun load() {
        if (recovery.failing) recovery.retryNow() else open(retryPosition = null)
    }

    /**
     * Opens the stream, afresh with a new link from the server: where it resumes, or at [retryPosition] when it tries
     * again after a failure.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stopped it opening, it tries again.
    private fun open(retryPosition: Long?) {
        loadJob?.cancel()
        val retrying = recovery.failing
        loaded = false
        restoreMs = null
        opening = true
        if (!retrying) rendered = false
        val ready = handedOver.also { handedOver = null }
        if (ready != null && !retrying && ready.player.playerError == null) {
            takeOver(ready)
            return
        }
        // A preload that failed opens again the usual way, in the same player.
        ready?.source?.release()
        loadJob = scope.launch {
            try {
                releaseSource()
                val source = openSource(slot)
                reports.linked()
                streamHold = source.hold
                cacheSession = source.cache
                // Played straight from the server now, so what the player buffers is what is on hand.
                if (source.cache == null) cachedMs = null
                downloaded = source.downloaded
                castable = source.castable
                livePlayer.fullDurationMs = source.liveDurationMs
                loadThumbnails(source)
                val saved = savedProgress(slot)
                watched = watched || saved?.watched == true
                val metadata = metadata(slot, title, episode)
                // A seek while this try opened moved where it resumes; read once nothing is left to wait for.
                requestedStartMs = recovery.resumeMs?.takeIf { retrying } ?: retryPosition
                    ?: startPositionSeconds?.millis() ?: freshStart(saved, source.serverPosition)
                startingPosition = requestedStartMs
                val item = mediaItem(slot, source, metadata)
                restoreMs = startingPosition.takeIf { source.liveDurationMs != null }
                limitSound()
                player.setMediaItem(item, LivePackagePlayer.startPositionMs(item, startingPosition))
                loaded = true
                player.playWhenReady = wantsPlay
                player.prepare()
                opening = false
            } catch (cancelled: CancellationException) {
                // A newer load took over; it says when it opened.
                throw cancelled
            } catch (failure: Exception) {
                Log.w("QuayPlayback", "Could not start playback", failure)
                opening = false
                val kind = playbackFailureOf(failure)
                reports.failed(kind, failure.toString())
                recovery.fail(kind)
            }
        }
    }

    /** What this profile last saved for [slot]; none for a trailer. */
    private suspend fun savedProgress(slot: PlaybackSlot): WatchProgress? = if (slot.trailer) {
        null
    } else {
        store.session.database.read {
            progress().slot(profile, TitleId(slot.titleId), slot.episodeId?.let(::EpisodeId))
        }
    }

    /** Where a video starts afresh: where it was [saved], else where the [server] saw it, else at the start. */
    private fun freshStart(saved: WatchProgress?, server: Double?): Long {
        val position = saved?.positionSeconds?.millis() ?: server?.millis() ?: 0L
        val duration = saved?.durationSeconds?.millis()
        // Watched to the very end, it starts over.
        return if (duration != null && position >= duration - 1_000) 0L else position
    }

    /** Plays [ready], which the previous episode's session opened and prepared for this one. */
    private fun takeOver(ready: PhonePreload) {
        streamHold = ready.source.hold
        cacheSession = ready.source.cache
        downloaded = ready.source.downloaded
        castable = ready.source.castable
        livePlayer.fullDurationMs = ready.source.liveDurationMs
        loadThumbnails(ready.source)
        watched = ready.watched
        startingPosition = ready.startMs
        loaded = true
        opening = false
        // What it learned while it waited came before this session listened.
        flags = PlayerFlags(player)
        follow(player.currentTracks)
        videoSize = player.videoSize
        rendered = player.videoSize.width > 0
        sample()
        limitSound()
        player.playWhenReady = wantsPlay
    }

    /** Fetches the thumbnails the server keeps beside [source]; a download and a trailer have none. */
    private fun loadThumbnails(source: Source) {
        if (trailer || source.downloaded) return
        // Those of a stream opened before a retry still fit.
        scope.launch { store.thumbnails(source.uri.toString())?.let { thumbnails = it } }
    }

    private fun releaseSource() {
        streamHold?.release()
        streamHold = null
        cacheSession?.close()
        cacheSession = null
        downloaded = false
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
            return Source(
                localUri,
                MimeTypes.APPLICATION_M3U8,
                serverPosition = null,
                castable = false,
                downloaded = true,
            )
        }
        val hold = PhoneDownloads.gate.holdForStream()
        var session: StreamSession? = null
        var opened = false
        try {
            val playback = app.phoneAuth.startPlayback(slot.videoId, slot.profileId)
            session = PhoneDownloads.streamCache.open(
                slot.videoId,
                playback.streamUrl,
                playback.packageId,
                surround = !PhoneDownloads.slowConnection.value,
            ) {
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
            val row = video(slot)
            tmdbArtworkUrl(row?.still, "w780") ?: tmdbArtworkUrl(row?.backdrop, "w780")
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
    override fun togglePlay() {
        val pauses = status.showsPause
        reports.acted(if (pauses) "pause" else "play")
        if (pauses) pause() else play()
    }

    /**
     * Plays, from the start when it played to the end; does nothing while play is already wanted. After an error it
     * tries the stream again at once, and plays once it is back.
     */
    override fun play() {
        if (recovery.failing) {
            wantsPlay = true
            recovery.retryNow()
            return
        }
        val action = status.onPlay
        if (action == PlayAction.NONE) return
        wantsPlay = true
        if (action == PlayAction.RESTART) player.seekTo(0)
        player.play()
    }

    override fun pause() {
        wantsPlay = false
        player.pause()
    }

    override fun sought(fromMs: Long, toMs: Long) = reports.sought(fromMs, toMs)

    override fun seekTo(positionMs: Long) {
        // While the stream fails, the next try resumes there.
        if (recovery.failing) {
            recovery.seekTo(positionMs.coerceIn(0, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE))
            sample()
            return
        }
        pendingSeekMs = positionMs.coerceAtLeast(0)
        // Shown at once, ahead of the next sample.
        this.positionMs = positionMs.coerceIn(0, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
        applyPendingSeek()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        flags = PlayerFlags(player)
        // A media control can pause or play the player directly, while the stream opens too.
        if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED)) wantsPlay = player.playWhenReady
        if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
            startWithinAvailable()
            val state = player.playbackState
            val opened = player.playerError == null && (state == Player.STATE_READY || state == Player.STATE_ENDED)
            if (loaded && restoreMs == null && opened) {
                recovery.recovered(requestedStartMs) { target -> pendingSeekMs = target }
            }
            applyPendingSeek()
        }
    }

    /** Moves a growing package's start back within what exists of it, once the player knows how much that is. */
    private fun startWithinAvailable() {
        val target = restoreMs ?: return
        if (!loaded) return
        val within = livePlayer.restorePositionMs(target) ?: return
        restoreMs = null
        if (within == target) return
        startingPosition = within
        player.seekTo(within)
        sample()
    }

    private fun applyPendingSeek() {
        val target = pendingSeekMs ?: return
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        if (!loaded || !player.isCurrentMediaItemSeekable) return
        pendingSeekMs = null
        player.seekTo(target.coerceIn(0, duration))
        sample()
    }

    /** The player stopped on an error: it holds where it stood and tries again, never closing. */
    override fun onPlayerError(error: PlaybackException) {
        val kind = error.kind()
        reports.failed(kind, "${error.errorCodeName}: ${error.cause ?: error.message}")
        recovery.fail(kind, player.currentPosition.takeIf { loaded })
        sample()
    }

    /** Seeks come from the media controls and Quay Connect too, straight to the player. */
    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) reports.asked(StallCause.SEEK)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (!isPlaying) savePosition()
    }

    override fun onTracksChanged(tracks: Tracks) = follow(tracks)

    override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) = follow(player.currentTracks)

    private fun follow(tracks: Tracks) {
        playerTracks = tracks
        resolutions = when {
            // A Cast device picks the resolution itself.
            trailer || isCasting -> emptyList()

            // For a moment, while the stream opens again.
            tracks.isEmpty -> resolutions

            else -> tracks.pictures().keys.sortedDescending()
        }
        if (!isCasting) selection.follow(tracks)
        cacheSession?.fetchResolution(prefetchResolution)
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        this.videoSize = videoSize
    }

    override fun onRenderedFirstFrame() {
        rendered = true
    }

    /**
     * The audio and subtitle tracks the player can play; the one the profile chose is selected. None is while the
     * player picks one itself ([automaticTrack]) or subtitles are off.
     */
    override val tracks: List<PlayerTrack>
        get() = playerTracks.playable(selection.preferred)

    override fun selectTrack(track: PlayerTrack) {
        reports.acted(track.kind.usageAction, track.language ?: track.label)
        selection.selectTrack(track)
    }

    override fun turnOffSubtitles() {
        reports.acted(PlayerTrackKind.TEXT.usageAction, "off")
        selection.turnOffSubtitles()
    }

    override fun automaticTrack(kind: PlayerTrackKind) = selection.automaticTrack(kind)

    override fun selectAutomaticTrack(kind: PlayerTrackKind) {
        reports.acted(kind.usageAction, "auto")
        selection.selectAutomaticTrack(kind)
    }

    override fun selectResolution(resolution: Resolution?) {
        if (resolution != this.resolution) reports.acted("quality", resolution?.toString() ?: "auto")
        selection.selectResolution(resolution, playerTracks)
        cacheSession?.fetchResolution(prefetchResolution)
    }

    /**
     * Plays only the sound, or the picture again. With the screen off the player drops its video track, so it
     * streams and decodes the sound alone, and the stream cache stops fetching the video ahead; with the screen on
     * again the video comes back where the sound is.
     */
    fun playSoundOnly(on: Boolean) {
        if (soundOnly == on) return
        selection.soundOnly = on
        cacheSession?.fetchVideo(!on)
    }

    private fun limitSound() {
        selection.limitSound(speed, streamHold != null && PhoneDownloads.slowConnection.value)
    }

    /** The video's shape from its synced metadata and the show's cover, for before the first frame. */
    override suspend fun preview(): PlayerPreview {
        val row = video(slot) ?: return PlayerPreview()
        return PlayerPreview(
            aspect = row.video?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height },
            coverUrl = tmdbArtworkUrl(row.backdrop, "w1280") ?: tmdbArtworkUrl(row.still, "original"),
        )
    }

    private suspend fun video(slot: PlaybackSlot): VideoDetail? =
        runCatching { store.session.database.read { titles().video(VideoId(slot.videoId)) } }.getOrNull()

    fun savePosition(finished: Boolean = false) {
        if (trailer) return
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: durationMs.takeIf { it > 0 } ?: return
        val failedAt = recovery.resumeMs?.takeIf { recovery.failing }
        val position = (failedAt ?: player.currentPosition).coerceIn(0, duration)
        // Still where it resumed, it has nothing new to save, unless it is left for the next episode.
        val unmoved = lastSave == null && position == startingPosition
        if (!loaded || (unmoved && !finished)) return
        watched = watched || position >= duration * 0.9
        val snapshot = Position(position / 1_000.0, duration / 1_000.0, watched, Clock.System.now())
        if (lastSave?.seconds == snapshot.seconds && lastSave?.watched == snapshot.watched) return
        if (sends.trySend(snapshot).isSuccess) lastSave = snapshot
    }

    fun close() {
        reports.close()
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

        /** What went wrong, for the error card: the server's answer where it gave one, else the kind of error. */
        fun PlaybackException.kind(): PlaybackFailure {
            var cause: Throwable? = cause
            while (cause != null) {
                if (cause is HttpDataSource.InvalidResponseCodeException) {
                    return playbackFailureOfStatus(cause.responseCode)
                }
                cause = cause.cause
            }
            return when (errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                -> PlaybackFailure.OFFLINE

                else -> playbackFailureOf(this)
            }
        }

        /** How often the screen learns where playback stands. */
        const val SAMPLE_MS = 100L

        /** How often the seeker learns what the stream cache holds of the video. */
        const val CACHED_SAMPLE_MS = 1_000L
    }
}

/** What the device is online through; null while it is offline. */
private fun Context.networkType(): String? {
    val connectivity = getSystemService(ConnectivityManager::class.java)
    val network = connectivity?.getNetworkCapabilities(connectivity.activeNetwork) ?: return null
    return when {
        network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        else -> "other"
    }
}

/**
 * Where a video plays from, and what it holds open for it ([hold], [cache]) until [release]. [liveDurationMs] is
 * set for a video whose package is still being made: how long the whole video is (0 when unknown). A [downloaded]
 * video plays from a finished download.
 */
internal class Source(
    val uri: Uri,
    val mimeType: String,
    val serverPosition: Double?,
    val castable: Boolean,
    val hold: StreamHold? = null,
    val cache: StreamSession? = null,
    val liveDurationMs: Long? = null,
    val downloaded: Boolean = false,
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

/** Keeps the profile's track choices while the picture or surround sound is temporarily off. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PhoneTrackSelection(private val player: Player, private val changed: () -> Unit) {
    var preferred by mutableStateOf(player.trackSelectionParameters)
        private set

    var soundOnly = false
        set(value) {
            field = value
            applySelection()
        }

    private var slowStream = false
    private var stereoOnly = false

    /** A receiver needs normal speed. Once bandwidth runs low, stay in stereo to avoid repeated interruptions. */
    fun limitSound(speed: Float, slow: Boolean) {
        slowStream = slowStream || slow
        val stereo = slowStream || speed != 1f
        if (stereo == stereoOnly) return
        stereoOnly = stereo
        applySelection()
    }

    fun selectTrack(track: PlayerTrack) {
        val chosen = track.key as? TrackSelectionOverride ?: return
        choose(chosen.type) { setOverrideForType(chosen) }
    }

    fun turnOffSubtitles() = choose(C.TRACK_TYPE_TEXT, off = true) {}

    fun automaticTrack(kind: PlayerTrackKind): Boolean {
        val type = kind.mediaType()
        return type !in preferred.disabledTrackTypes && preferred.overrides.values.none { it.type == type }
    }

    fun selectAutomaticTrack(kind: PlayerTrackKind) = choose(kind.mediaType()) {}

    /** The resolution the profile chose; null while the player picks it by the connection. */
    var resolution by mutableStateOf<Resolution?>(null)
        private set

    fun selectResolution(resolution: Resolution?, tracks: Tracks) {
        this.resolution = resolution
        choose(C.TRACK_TYPE_VIDEO) { tracks.pictures()[resolution]?.let(::setOverrideForType) }
    }

    /** Keeps to the chosen resolution in [tracks]: a stream opened again may describe its picture differently. */
    fun follow(tracks: Tracks) {
        val pictures = tracks.pictures()
        if (resolution == null || pictures.isEmpty()) return
        val choice = pictures[resolution]
        if (choice != null && preferred.overrides[choice.mediaTrackGroup] == choice) return
        selectResolution(resolution.takeIf { choice != null }, tracks)
    }

    /** Chooses [type]'s track afresh: none of the profile's, on unless [off], then whatever [choice] sets. */
    private fun choose(type: Int, off: Boolean = false, choice: TrackSelectionParameters.Builder.() -> Unit) {
        preferred =
            preferred.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, off).apply(choice).build()
        applySelection()
    }

    private fun applySelection() {
        changed()
        val heard = if (stereoOnly) inStereo(preferred) else preferred
        player.trackSelectionParameters = if (soundOnly) withoutPicture(heard) else heard
    }
}

/**
 * The audio and subtitle tracks the player can play, those [selection] picks marked as selected. An audio track is
 * listed once, however many versions of it there are ([audioChoice]).
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun Tracks.playable(selection: TrackSelectionParameters): List<PlayerTrack> = groups.flatMap { group ->
    val off = group.type in selection.disabledTrackTypes
    val picked = if (off) emptyList() else selection.overrides[group.mediaTrackGroup]?.trackIndices.orEmpty()
    when (group.type) {
        C.TRACK_TYPE_AUDIO -> listOfNotNull(
            group.audioChoice(this)?.let { group.playerTrack(PlayerTrackKind.AUDIO, it, picked.isNotEmpty()) },
        )

        C.TRACK_TYPE_TEXT -> (0 until group.length).filter(group::isTrackSupported).map { index ->
            val choice = TrackSelectionOverride(group.mediaTrackGroup, index)
            group.playerTrack(PlayerTrackKind.TEXT, choice, index in picked)
        }

        else -> emptyList()
    }
}

/** How to choose each resolution of the picture the player can play. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun Tracks.pictures(): Map<Resolution, TrackSelectionOverride> =
    groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) && group.getTrackFormat(it).height > 0 }
            // The sharpest of those with the same name comes last, and wins.
            .sortedBy { group.getTrackFormat(it).run { width * height } }
            .map { index ->
                val format = group.getTrackFormat(index)
                Resolution.of(format.width, format.height) to TrackSelectionOverride(group.mediaTrackGroup, index)
            }
    }.toMap()

@androidx.annotation.OptIn(UnstableApi::class)
private fun Tracks.Group.playerTrack(kind: PlayerTrackKind, choice: TrackSelectionOverride, selected: Boolean) =
    getTrackFormat(choice.trackIndices.first()).let { PlayerTrack(kind, it.language, it.label, selected, choice) }

private fun PlayerTrackKind.mediaType(): Int = when (this) {
    PlayerTrackKind.AUDIO -> C.TRACK_TYPE_AUDIO
    PlayerTrackKind.TEXT -> C.TRACK_TYPE_TEXT
}

/** [parameters] without the picture: the player loads no video, only the sound and subtitles. */
internal fun withoutPicture(parameters: TrackSelectionParameters): TrackSelectionParameters =
    parameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()

/** The phone's own ExoPlayer: streams from the server go through the stream cache while one of its sessions is open. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun phoneExoPlayer(app: QuayApplication): ExoPlayer = ExoPlayer.Builder(app)
    .setTrackSelector(StreamTrackSelector(app))
    .setBandwidthMeter(DefaultBandwidthMeter.getSingletonInstance(app))
    .setMediaSourceFactory(LivePackageMediaSourceFactory(StreamCacheDataSource.Factory(DefaultDataSource.Factory(app))))
    .setLoadControl(phoneLoadControl(Runtime.getRuntime().maxMemory()))
    .setSeekBackIncrementMs(10_000)
    .setSeekForwardIncrementMs(10_000)
    .build().apply {
        setAudioAttributes(AudioAttributes.DEFAULT, true)
        setHandleAudioBecomingNoisy(true)
        // Keeps the device and Wi-Fi awake while it plays, so a stream goes on with the screen off.
        setWakeMode(C.WAKE_MODE_NETWORK)
    }

/**
 * The memory budget for media buffered ahead in [phoneExoPlayer]. The target is a quarter of the app's heap
 * ([maxHeapBytes]), bounded by ExoPlayer's minimum and its default budget for a stream with video and audio. The
 * default budget (about 144 MB) is meant for a stream arriving at network speed. The cache serves it from disk, so a
 * high-bitrate video filled it within seconds and took the app past its heap. What lies further ahead stays on disk.
 *
 * It keeps no back buffer: what was buffered counts toward the same bytes, so a back buffer could fill the whole
 * budget and stop loading ahead. A seek back reads from the stream cache, which keeps the last minute on disk.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun phoneLoadControl(maxHeapBytes: Long): DefaultLoadControl = DefaultLoadControl.Builder()
    .setTargetBufferBytes(playerBufferBytes(maxHeapBytes))
    .build()

/** The bytes of media [phoneLoadControl] buffers, for an app whose heap may grow to [maxHeapBytes]. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun playerBufferBytes(maxHeapBytes: Long): Int = (maxHeapBytes / HEAP_SHARE_FOR_PLAYER_BUFFER)
    .coerceIn(
        DefaultLoadControl.DEFAULT_MIN_BUFFER_SIZE.toLong(),
        (DefaultLoadControl.DEFAULT_VIDEO_BUFFER_SIZE + DefaultLoadControl.DEFAULT_AUDIO_BUFFER_SIZE).toLong(),
    ).toInt()

/** The player's buffer takes one part in this many of the heap: two players (one preloading) still leave half. */
private const val HEAP_SHARE_FOR_PLAYER_BUFFER = 4L
