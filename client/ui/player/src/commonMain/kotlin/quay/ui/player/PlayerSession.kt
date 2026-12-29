package quay.ui.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import quay.data.db.WatchProgress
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
import quay.player.playbackStatus
import quay.ui.shared.IoDispatcher
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.tmdbArtworkUrl
import kotlin.time.Clock
import kotlin.time.Instant

/** A stream to play: its URL, where the server last saw the profile in it, and what to free on close. */
class PlayerStream(
    val url: String,
    val positionSeconds: Double? = null,
    val release: () -> Unit = {},
    /** The server's URL of the stream, for handing playback on to another device; [url] may be local. */
    val shareUrl: String = url,
    /** Told where the playhead is, about every second, so a stream cache knows what to keep and fetch. */
    val onPosition: (Double) -> Unit = {},
    /**
     * Set while the server still makes the video's package: how long the whole video is (0 when unknown). Its
     * playlists grow until they end, and only what they list plays.
     */
    val liveDurationSeconds: Double? = null,
    /** Lets the backend prepare the current player immediately before a seek. */
    val beforeSeek: (VideoPlayerState, Long) -> Unit = { _, _ -> },
    /** Whether it plays from a finished download rather than the server. */
    val downloaded: Boolean = false,
    /**
     * Where the stream plays in one resolution alone from a position (in ms) on, for a player that can't be held to
     * one of those [url] has (AVPlayer): it opens the video again there. Empty where it can, and where there is only
     * one.
     */
    val resolutions: Map<Resolution, (Long) -> String> = emptyMap(),
) {
    /** Where to open the video [startMs] in, to play it in [resolution] if that has a stream of its own. */
    internal fun urlIn(resolution: Resolution?, startMs: Long): String = resolutions[resolution]?.invoke(startMs) ?: url
}

/** Where the shared player gets its streams; each app has its own. */
interface PlayerBackend {
    /** Opens [videoId] for playback: a local copy where there is one, the server's stream otherwise. */
    suspend fun open(videoId: String): PlayerStream

    /** Opens the YouTube trailer [youtubeId], streamed straight from YouTube; only apps that play trailers do. */
    suspend fun openTrailer(youtubeId: String): PlayerStream =
        throw UnsupportedOperationException("This app does not stream trailers")
}

/**
 * A player opened ahead for the episode that follows ([videoId]), paused where it will start ([startMs]) so it
 * buffers; [PlayerHandoff] hands it to that episode's session, which plays it at once.
 */
class PreloadedPlayer internal constructor(
    internal val videoId: String,
    internal val player: VideoPlayerState,
    internal val stream: PlayerStream,
    internal val startMs: Long,
    internal val watched: Boolean,
) {
    internal fun dispose() {
        stream.release()
        player.dispose()
    }
}

/**
 * Carries a [PreloadedPlayer] from the session that loaded it to the next episode's session. A player nobody takes
 * within [UNCLAIMED_MS] (the next episode went to another device, say) is let go.
 */
internal object PlayerHandoff {
    private var waiting: PreloadedPlayer? = null

    fun put(preloaded: PreloadedPlayer, scope: CoroutineScope) {
        waiting?.takeIf { it !== preloaded }?.dispose()
        waiting = preloaded
        scope.launch {
            delay(UNCLAIMED_MS)
            if (waiting === preloaded) {
                waiting = null
                preloaded.dispose()
            }
        }
    }

    /** The player preloaded for [videoId], which the caller owns from now on; null when there is none. */
    fun take(videoId: String): PreloadedPlayer? = waiting?.takeIf { it.videoId == videoId }?.also { waiting = null }

    private const val UNCLAIMED_MS = 10_000L
}

/**
 * One playback session: owns the Nucleus player (AVFoundation on macOS, the page's `<video>` in the browser), resumes
 * from the saved position and writes progress back to the local database. When the stream fails it never gives up: it
 * holds where it stood and opens the stream again, with a fresh link, until it plays ([PlaybackRecovery]); only the
 * user closes the player.
 */
class PlayerSession(
    private val request: PlaybackRequest,
    private val store: ProfileSyncStore,
    private val backend: PlayerBackend,
    /** Outlives the player so the final progress write still lands after it closes. */
    private val hostScope: CoroutineScope,
    screenScope: CoroutineScope,
    /** Makes this session's players; tests pass one that plays without video ([createVideoPlayerState] otherwise). */
    private val newPlayer: () -> VideoPlayerState = { createVideoPlayerState() },
) : PlayerPlayback {
    /** This session's work, which [close] ends: the screen stays on through a show's episodes, one session each. */
    private val scope = CoroutineScope(screenScope.coroutineContext + Job(screenScope.coroutineContext[Job]))

    override val title: String get() = request.title
    override val episode: String? get() = request.subtitle

    /** A YouTube trailer: it neither resumes nor saves progress, and has nothing to skip. */
    override val trailer: Boolean get() = request.trailer

    /** The player the previous episode's session loaded for this one, if it did; it plays from where it waits. */
    private var handedOver: PreloadedPlayer? = if (request.trailer) null else PlayerHandoff.take(request.videoId)
    val player: VideoPlayerState = handedOver?.player ?: newPlayer()

    /** The next episode's player while it loads ahead ([preload]), until it is handed on ([handOver]) or let go. */
    private var preloaded: PreloadedPlayer? = null
    private var preloadJob: Job? = null

    /** Tries the stream again after it failed, from where it stood, for as long as the session is open. */
    private val recovery = PlaybackRecovery(scope) { resume -> open(resume) }

    override val error: String? get() = recovery.failure?.message
    override val retryAtMs: Long? get() = recovery.nextRetryAtMs
    private var preparing by mutableStateOf(true)

    /** Whether playback stands where it resumes: the resume seek landed, gave up, or wasn't needed. */
    private var settled by mutableStateOf(false)

    /**
     * Whether the resume seek gave up without landing: the player then stands where it opened, not where the user
     * left it, so it opens paused and saves nothing until the user plays or seeks.
     */
    private var resumeMissed by mutableStateOf(false)

    /** Whether play is wanted while the stream opens; once it is open, Nucleus's [VideoPlayerState.isPlaying] is. */
    private var wantsPlay by mutableStateOf(!request.startPaused)

    /** Whether it played to the end; Nucleus only says so through [VideoPlayerState.onPlaybackEnded]. */
    private var ended by mutableStateOf(false)

    /**
     * What playback does, from the shared model every platform uses. Nucleus's [VideoPlayerState.isPlaying] is
     * only whether play is wanted (it stays true while AVPlayer or the browser stalls for media) and
     * [VideoPlayerState.isLoading] says it waits; read this rather than either, so a stall shows as loading.
     */
    override val status: PlaybackStatus
        get() {
            val opening = preparing || !player.hasMedia
            val failing = recovery.failing
            return playbackStatus(
                opening = opening,
                failed = failing,
                ended = ended,
                buffering = player.isLoading,
                playWhenReady = if (opening || failing) wantsPlay else player.isPlaying,
                positionMs = positionMs,
                durationMs = durationMs,
            )
        }

    /** Where the video stands while it opens again in another resolution ([selectResolution]); null otherwise. */
    private var reopenMs by mutableStateOf<Long?>(null)

    /** While the stream fails, where it stopped (or was seeked to since): the player itself may stand anywhere. */
    override val positionMs: Long
        get() = recovery.resumeMs?.takeIf { recovery.failing } ?: reopenMs
            ?: player.playback.positionMs.coerceAtLeast(0)

    /** The whole video's duration while its package is still being made ([PlayerStream.liveDurationSeconds]). */
    private var liveDurationMs by mutableStateOf<Long?>(null)

    /**
     * How much of a video still being made exists: the end of what the player can seek in while it plays it as a
     * growing (live) stream; null once its playlists ended, and for any other video.
     */
    private val availableMs: Long?
        get() {
            if (liveDurationMs == null || !player.playback.isLive) return null
            return player.playback.seekableEndMs.coerceAtLeast(0)
        }

    /**
     * The video's duration; while its package is still being made, the whole video's, beyond what exists. Still
     * known while the stream fails and opens again.
     */
    override val durationMs: Long get() = playerDurationMs.takeIf { it > 0 } ?: knownDurationMs

    /** The live edge can move for the entire upload. Only a known runtime or actual end can identify credits. */
    internal val episodeDurationMs: Long
        get() = when {
            !resumed || recovery.failing -> 0L
            ended || availableMs == null -> durationMs
            else -> liveDurationMs ?: 0L
        }
    private var knownDurationMs by mutableLongStateOf(0L)

    /** The duration the player says now, the whole video's while its package is still being made. */
    private val playerDurationMs: Long
        get() {
            val available = availableMs ?: return player.playback.durationMs.coerceAtLeast(0)
            return maxOf(liveDurationMs ?: 0L, available, player.playback.durationMs)
        }

    /** Whether the player knows where it can seek: the video's duration, or what exists of a growing one. */
    private fun VideoPlayerState.canSeek(): Boolean =
        playback.durationMs > 0 || (playback.isLive && playback.seekableEndMs > 0)

    /** User volume to restore after the foreground player has sampled a late live range. */
    private var startupVolume by mutableStateOf<Float?>(null)

    /** Nucleus samples a live range at readiness and then only while playing. AVPlayer can publish it later. */
    private suspend fun VideoPlayerState.awaitSeekable() {
        snapshotFlow { canSeek() || (hasMedia && playback.isLive) || error != null }.first { it }
        if (canSeek() || error != null) return
        val previousVolume = volume
        if (this === player) startupVolume = previousVolume
        volume = 0f
        try {
            play()
            checkNotNull(
                withTimeoutOrNull(LIVE_RANGE_WAIT_MS) {
                    snapshotFlow { canSeek() || error != null }.first { it }
                },
            ) { "Live stream has no seekable range" }
        } finally {
            pause()
            if (this === player) {
                volume = startupVolume ?: previousVolume
                startupVolume = null
            } else {
                volume = previousVolume
            }
        }
    }

    /**
     * Seeks to [startMs] once the player knows where it can seek, within what exists of a growing package; a
     * growing package would otherwise open at its end, as live streams do.
     */
    private suspend fun VideoPlayerState.seekWhenReady(startMs: Long, opened: PlayerStream) {
        awaitSeekable()
        check(error == null) { "Preloaded stream failed to open" }
        val end = playback.seekableEndMs.takeIf { playback.isLive }
        val target = end?.let { startMs.coerceAtMost((it - LIVE_EDGE_MS).coerceAtLeast(0)) } ?: startMs
        opened.beforeSeek(this, target)
        playback.seekToMillis(target)
    }

    private fun seekPlayer(positionMs: Long) {
        stream?.beforeSeek?.invoke(player, positionMs)
        player.playback.seekToMillis(positionMs)
    }

    /** [positionMs] within what exists of a video still being made, a little before its end. */
    private fun withinAvailable(positionMs: Long): Long {
        val available = availableMs ?: return positionMs
        return positionMs.coerceAtMost((available - LIVE_EDGE_MS).coerceAtLeast(0))
    }

    /** Where the video last played, for where to resume when it fails. */
    private var lastPositionMs = 0L

    /** The audio and subtitle tracks the user picked, by kind, to pick again in a stream opened anew; null is off. */
    private val chosenTracks = mutableMapOf<TrackType, TrackChoice?>()
    private var reapplyTracks = false

    override val tracks: List<PlayerTrack>
        get() = player.tracks.mapNotNull { track ->
            val kind = when (track.type) {
                TrackType.AUDIO -> PlayerTrackKind.AUDIO
                TrackType.TEXT -> PlayerTrackKind.TEXT
                else -> return@mapNotNull null
            }
            PlayerTrack(kind, track.language, track.label, track.selected, track)
        }

    override fun selectTrack(track: PlayerTrack) {
        val chosen = track.key as? MediaTrack ?: return
        reports.asked(StallCause.TRACK)
        reports.acted(track.kind.usageAction, track.language ?: track.label)
        chosenTracks[chosen.type] = TrackChoice(chosen.language, chosen.label)
        player.selectTrack(chosen)
    }

    override fun turnOffSubtitles() {
        reports.acted(PlayerTrackKind.TEXT.usageAction, "off")
        chosenTracks[TrackType.TEXT] = null
        player.clearTrackSelection(TrackType.TEXT)
    }

    /** Picks again the tracks the user chose before the stream opened anew, which starts on its own defaults. */
    private fun reapplyChosenTracks(available: List<MediaTrack>) {
        for ((type, choice) in chosenTracks) {
            if (choice == null) {
                player.clearTrackSelection(type)
                continue
            }
            val match = available.firstOrNull {
                it.type == type && it.language == choice.language &&
                    it.label == choice.label
            }
            if (match != null && !match.selected) player.selectTrack(match)
        }
    }

    override var resolutions by mutableStateOf(emptyList<Resolution>())
        private set
    override var resolution by mutableStateOf<Resolution?>(null)
        private set

    override fun selectResolution(resolution: Resolution?) {
        if (resolution == this.resolution) return
        this.resolution = resolution
        reports.asked(StallCause.TRACK)
        reports.acted("quality", resolution?.toString() ?: "auto")
        if (stream?.resolutions.isNullOrEmpty() && reopenMs == null) holdResolution() else reopen(standsAt())
    }

    /** Where the video stands, or where it resumes while it has yet to get there. */
    private fun standsAt(): Long = reopenMs ?: if (settled && !resumeMissed) positionMs else startingPosition

    /** Holds the player to the chosen resolution, or leaves the picture to it again. */
    private fun holdResolution() {
        val variant = player.tracks.filter { it.resolution != null && it.resolution == resolution }
            .maxByOrNull { it.width * it.height }
        if (variant != null) player.selectTrack(variant) else player.clearTrackSelection(TrackType.VIDEO)
    }

    /** Opens the stream again at [positionMs], in the chosen resolution. */
    private fun reopen(positionMs: Long) {
        if (recovery.failing) {
            recovery.retryNow()
        } else {
            reopenMs = positionMs
            open(positionMs)
        }
    }

    private val MediaTrack.resolution: Resolution?
        get() = if (type == TrackType.VIDEO && width > 0 && height > 0) Resolution.of(width, height) else null

    override var speed: Float
        get() = player.playbackSpeed
        set(value) {
            if (value != player.playbackSpeed) reports.acted("speed", value.toString())
            player.playbackSpeed = value
        }

    override var volume: Float
        get() = startupVolume ?: player.volume
        set(value) {
            if (startupVolume != null) startupVolume = value.coerceIn(0f, 1f) else player.volume = value
        }

    private val sends = Channel<Position>(Channel.CONFLATED)
    private val titleId = TitleId(request.titleId)
    private val episodeId = request.episodeId?.let(::EpisodeId)
    private var lastSave: Position? = null
    private var startingPosition = 0L

    /** Whether [player] has the stream opened last; while that one opens, it plays the one before. */
    private var loaded by mutableStateOf(false)
    private var watched = false
    private var loadJob: Job? = null
    private var stream by mutableStateOf<PlayerStream?>(null)

    override var thumbnails by mutableStateOf<VideoThumbnails?>(null)
        private set

    /** Tells telemetry how long the stream takes to start, and of every stall and failure after. */
    private val reports = PlaybackReports(
        PlaybackSubject(
            request.videoId,
            request.title,
            request.subtitle,
            request.trailer,
            handedOver != null,
            downloaded = { stream?.downloaded == true },
            titleId = request.titleId,
            profileId = store.profileId.value,
        ),
        positionMs = { positionMs },
        failing = { recovery.failing },
        durationMs = { durationMs },
        details = { player.playback.run { usageDetails(stored, videoWidth, videoHeight, speed) } },
    )

    /** What is known of the video's file, for [reports]. */
    private var stored: VideoDetail? = null

    /** The URL of the stream that plays, once it opened; for handing it on to a Cast receiver. */
    val streamUrl: String? get() = stream?.shareUrl

    init {
        hostScope.launch {
            val repository = OfflineFirstProgressRepository(store.session.database)
            for (position in sends) {
                try {
                    repository.saveProgress(
                        store.profileId,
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
                    // A missed write is retried by the next periodic save.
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
            snapshotFlow { positionMs / 1_000 }.collect { seconds -> stream?.onPosition?.invoke(seconds.toDouble()) }
        }
        scope.launch {
            snapshotFlow { status.playing }.drop(1).collect { playing -> if (!playing) savePosition() }
        }
        scope.launch {
            snapshotFlow { playerDurationMs }.collect { if (it > 0) knownDurationMs = it }
        }
        scope.launch {
            snapshotFlow { player.playback.positionMs }.collect { position ->
                if (resumed && !recovery.failing && player.error == null) lastPositionMs = position.coerceAtLeast(0)
            }
        }
        scope.launch {
            snapshotFlow { stream?.takeUnless { trailer || it.downloaded }?.shareUrl }.collectLatest { url ->
                // Those of a stream opened before a retry still fit.
                if (url != null) store.thumbnails(url)?.let { thumbnails = it }
            }
        }
        if (!trailer) scope.launch { stored = video() }
        reports.follow(scope) { PlaybackReading(status.phase, status.playWhenReady, showsVideo, atLiveEdge()) }
        // AVPlayer can stay buffering without reporting an error. Reset the timer on progress or pause.
        scope.launch {
            snapshotFlow { stalledPosition() }.collectLatest { position ->
                if (position == null) return@collectLatest
                val timeout = if (resolution == null) STALL_TIMEOUT_MS else HELD_STALL_TIMEOUT_MS
                delay(timeout)
                if (stalledPosition() == position) {
                    reports.failed(PlaybackFailure.STREAM, "stalled for ${timeout / 1_000} s")
                    recovery.fail(PlaybackFailure.STREAM, position)
                }
            }
        }
        // The player stopped on an error: it holds where it stood and tries again, never closing.
        scope.launch {
            snapshotFlow { player.error }.collect { failure ->
                if (failure != null && loaded) {
                    val resume = if (settled && !resumeMissed) lastPositionMs else startingPosition
                    val kind = failure.kind(again = recovery.attempts > 0)
                    reports.failed(kind, failure.toString())
                    recovery.fail(kind, resume)
                }
            }
        }
        // Back: the stream opened again, stands where it resumes and has media to play. A package still being made
        // has no duration, only what exists of it so far.
        scope.launch {
            snapshotFlow {
                recovery.failing && resumed && player.hasMedia && !player.isLoading &&
                    player.error == null && player.canSeek()
            }.collect { back ->
                if (back) {
                    recovery.recovered(startingPosition) { target ->
                        val within = withinAvailable(target)
                        // Where the try already stands, when a seek since went past what exists of the video.
                        if (within != startingPosition) seekPlayer(within)
                        lastPositionMs = within
                    }
                }
            }
        }
        scope.launch {
            // The browser's player knows its tracks before it takes a choice of them.
            snapshotFlow { player.tracks.takeIf { loaded && player.hasMedia }.orEmpty() }.collect { available ->
                if (available.isEmpty()) return@collect
                val alone = stream?.resolutions.orEmpty().keys
                if (!trailer) {
                    resolutions = alone.ifEmpty { available.mapNotNull { it.resolution }.toSet() }.sortedDescending()
                }
                if (resolution !in resolutions) resolution = null
                if (reapplyTracks) {
                    reapplyTracks = false
                    reapplyChosenTracks(available)
                    if (resolution != null && alone.isEmpty()) holdResolution()
                }
            }
        }
        player.onPlaybackEnded = {
            ended = true
            savePosition()
        }
    }

    private fun stalledPosition(): Long? {
        val buffering = player.isPlaying && player.isLoading && player.error == null
        if (!resumed || ended || !buffering) return null
        val position = player.playback.positionMs.coerceAtLeast(0)
        // Waiting for the uploader to supply more media is normal at the end of a growing playlist.
        return position.takeUnless { atLiveEdge() }
    }

    /** Whether it plays at the end of what exists of a video still being made. */
    private fun atLiveEdge(): Boolean =
        availableMs?.let { player.playback.positionMs.coerceAtLeast(0) >= it - LIVE_EDGE_MS } == true

    override fun load() {
        if (recovery.failing) {
            recovery.retryNow()
        } else {
            open(retryStart(loaded, resumeMissed, startingPosition, positionMs))
        }
    }

    /**
     * Opens the stream, afresh with a new link from the backend: where it resumes ([startPosition]), or at
     * [retryPosition] when it tries again after a failure.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever stopped it opening, it tries again.
    private fun open(retryPosition: Long?) {
        loadJob?.cancel()
        val retrying = recovery.failing
        loaded = false
        settled = false
        resumeMissed = false
        preparing = true
        ended = false
        reapplyTracks = true
        val ready = handedOver.also { handedOver = null }
        if (ready != null && !retrying && player.error == null) {
            takeOver(ready)
            return
        }
        // A preload that failed opens again the usual way, in the same player.
        ready?.stream?.release()
        player.clearError()
        loadJob = scope.launch {
            try {
                stream?.release()
                stream = null
                val opened = if (trailer) backend.openTrailer(request.videoId) else backend.open(request.videoId)
                stream = opened
                reports.linked()
                liveDurationMs = opened.liveDurationSeconds?.millis()
                val saved = if (trailer) {
                    null
                } else {
                    savedProgress(request)
                }
                watched = watched || saved?.watched == true
                startingPosition = startPosition(
                    recovery.resumeMs ?: retryPosition,
                    saved?.positionSeconds?.millis() ?: opened.positionSeconds?.millis(),
                    saved?.durationSeconds?.millis(),
                )
                openAt(opened.urlIn(resolution, startingPosition))
                lastPositionMs = startingPosition
                settled = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val kind = playbackFailureOf(failure)
                reports.failed(kind, failure.toString())
                recovery.fail(kind, reopenMs ?: startingPosition.takeIf { loaded })
            } finally {
                if (isActive) {
                    preparing = false
                    reopenMs = null
                }
            }
        }
    }

    /** What this profile last saved for [request]. */
    private suspend fun savedProgress(request: PlaybackRequest): WatchProgress? = store.session.database.read {
        progress().slot(store.profileId, TitleId(request.titleId), request.episodeId?.let(::EpisodeId))
    }

    /** Plays [ready], which the previous episode's session opened and seeked for this one. */
    private fun takeOver(ready: PreloadedPlayer) {
        stream = ready.stream
        liveDurationMs = ready.stream.liveDurationSeconds?.millis()
        watched = ready.watched
        startingPosition = ready.startMs
        lastPositionMs = ready.startMs
        loaded = true
        settled = true
        preparing = false
        if (wantsPlay) player.play()
    }

    /**
     * Opens [next] in a second player, paused where it will start, so it buffers while this one plays on; a later
     * call for another video replaces it. [handOver] passes it on.
     */
    fun preload(next: PlaybackRequest) {
        if (trailer || next.trailer) return
        if (preloaded?.videoId == next.videoId || preloadJob?.isActive == true) return
        preloaded?.dispose()
        preloaded = null
        preloadJob = scope.launch {
            var opened: PlayerStream? = null
            var nextPlayer: VideoPlayerState? = null
            try {
                opened = backend.open(next.videoId)
                val saved = savedProgress(next)
                val position = saved?.positionSeconds?.millis() ?: opened.positionSeconds?.millis() ?: 0L
                val savedDuration = saved?.durationSeconds?.millis()
                val start = if (savedDuration != null && position >= savedDuration - 1_000) 0L else position
                nextPlayer = newPlayer().apply { volume = this@PlayerSession.volume }
                nextPlayer.openUri(opened.url, InitialPlayerState.PAUSE)
                if (start > 0 || opened.liveDurationSeconds != null) nextPlayer.seekWhenReady(start, opened)
                preloaded = PreloadedPlayer(next.videoId, nextPlayer, opened, start, saved?.watched == true)
            } catch (cancelled: CancellationException) {
                nextPlayer?.dispose()
                opened?.release()
                throw cancelled
            } catch (_: Exception) {
                // The next episode opens the usual way instead.
                nextPlayer?.dispose()
                opened?.release()
            }
        }
    }

    /**
     * Hands the player loaded for [next] ([preload]) on to [next]'s session, which the caller opens right after; a
     * preload still under way is given up, and [next] opens the usual way.
     */
    fun handOver(next: PlaybackRequest) {
        preloadJob?.cancel()
        val ready = preloaded?.takeIf { it.videoId == next.videoId } ?: return
        preloaded = null
        ready.player.volume = volume
        PlayerHandoff.put(ready, hostScope)
    }

    /**
     * Where playback starts: where it stood before a retry, where another device handed it over, or the saved
     * position, unless that is at the very end, which starts over.
     */
    private fun startPosition(retry: Long?, saved: Long?, savedDuration: Long?): Long {
        if (retry != null) return retry
        // Moved here from another device: carry on where it stood there.
        request.startPositionSeconds?.let { return it.millis() }
        val position = saved ?: 0L
        return if (savedDuration != null && position >= savedDuration - 1_000) 0L else position
    }

    /**
     * Opens [url] at [startingPosition]. AVPlayer drops a seek issued while it starts playing, so one that resumes
     * opens paused, seeks, then plays. A missed seek leaves it paused on first open, or schedules another retry.
     */
    private suspend fun openAt(url: String) {
        val resumes = startingPosition > 0 || recovery.resumeMs != null || liveDurationMs != null
        player.openUri(url, if (wantsPlay && !resumes) InitialPlayerState.PLAY else InitialPlayerState.PAUSE)
        loaded = true
        if (!resumes) return
        // AVPlayer drops seeks issued before the item knows its duration.
        player.awaitSeekable()
        if (player.error != null) return
        // A seek while this try opened moved where it resumes.
        startingPosition = withinAvailable(recovery.resumeMs ?: startingPosition)
        val landed = if (startingPosition == 0L) {
            // A growing stream opens at its live edge even when it should start at zero.
            seekPlayer(0L)
            true
        } else {
            seekUntilLanded(
                start = startingPosition,
                waitMs = if (wantsPlay) RESUME_PLAY_WAIT_MS else RESUME_WAIT_MS,
                seek = ::seekPlayer,
                position = { player.playback.positionMs },
            )
        }
        if (player.error != null) return
        if (!landed) {
            resumeMissed = true
            if (recovery.failing) recovery.fail(PlaybackFailure.STREAM) else wantsPlay = false
        } else if (wantsPlay) {
            player.play()
        }
    }

    override val aspect: Float?
        get() {
            val engine = player.playback
            return if (engine.videoWidth > 0 && engine.videoHeight > 0) {
                engine.videoWidth.toFloat() / engine.videoHeight
            } else {
                null
            }
        }

    /**
     * Whether playback stands where it resumed, so [positionMs] is where it is rather than where it opened: not
     * after a resume seek that never landed, until the user plays or seeks.
     */
    private val resumed: Boolean get() = settled && !preparing && !resumeMissed

    /** Where a restart can resume, including the held playhead while a replacement stream opens. */
    internal val checkpointPositionMs: Long? get() = recovery.resumeMs ?: positionMs.takeIf { resumed }

    /**
     * Whether the video shows frames of its own yet: sized, loaded and standing where it resumes. While the stream
     * fails and opens again, what it last showed stays rather than the cover.
     */
    override val showsVideo: Boolean get() = player.playback.videoWidth > 0 && !loading && (settled || recovery.failing)

    /** The video's shape from its synced metadata and the show's cover, for before the first frame. */
    override suspend fun preview(): PlayerPreview {
        val row = video() ?: return PlayerPreview()
        return PlayerPreview(
            aspect = row.video?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height },
            coverUrl = tmdbArtworkUrl(row.backdrop, "w1280") ?: tmdbArtworkUrl(row.still, "original"),
        )
    }

    /** The episode still, or the title's backdrop, for Now Playing; null when neither is known. */
    suspend fun artworkUrl(): String? {
        val row = video()
        return tmdbArtworkUrl(row?.still, "w780") ?: tmdbArtworkUrl(row?.backdrop, "w780")
    }

    private suspend fun video(): VideoDetail? =
        runCatching { store.session.database.read { titles().video(VideoId(request.videoId)) } }.getOrNull()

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
            ended = false
            recovery.retryNow()
            return
        }
        val action = status.onPlay
        if (action == PlayAction.NONE) return
        // Played from where it stands, that is where the user is now.
        resumeMissed = false
        wantsPlay = true
        if (action == PlayAction.RESTART) seekTo(0)
        ended = false
        player.play()
    }

    override fun pause() {
        wantsPlay = false
        if (startupVolume == null) player.pause()
    }

    override fun sought(fromMs: Long, toMs: Long) = reports.sought(fromMs, toMs)

    override fun seekTo(positionMs: Long) {
        val duration = durationMs
        if (duration <= 0) return
        ended = false
        val target = positionMs.coerceIn(0, duration)
        // While the stream fails, the next try resumes there.
        if (recovery.failing) {
            recovery.seekTo(target)
        } else if (reopenMs != null) {
            reopen(target)
        } else {
            resumeMissed = false
            reports.asked(StallCause.SEEK)
            seekPlayer(withinAvailable(target))
        }
    }

    private fun savePosition(finished: Boolean = false) {
        if (trailer || preparing) return
        val duration = durationMs.takeIf { it > 0 } ?: return
        val position = positionMs.coerceIn(0, duration)
        // Still where it resumed, it has nothing new to save, unless it is left for the next episode.
        val unmoved = lastSave == null && position == startingPosition
        val nothingNew = !loaded || (unmoved && !finished)
        // Short of where it resumes, it would replace the saved position with where it opened.
        if (nothingNew || resumeMissed) return
        watched = watched || position >= duration * 0.9
        val snapshot = Position(position / 1_000.0, duration / 1_000.0, watched, Clock.System.now())
        if (lastSave?.seconds == snapshot.seconds && lastSave?.watched == snapshot.watched) return
        if (sends.trySend(snapshot).isSuccess) lastSave = snapshot
    }

    /** Left from its credits for the next episode: it counts as watched, however early its credits start. */
    fun finish() {
        if (!loaded) return
        watched = true
        savePosition(finished = true)
    }

    fun close() {
        reports.close()
        loadJob?.cancel()
        preloadJob?.cancel()
        preloaded?.dispose()
        preloaded = null
        // Its player is this session's own, disposed below.
        handedOver?.stream?.release()
        handedOver = null
        savePosition()
        sends.close()
        scope.cancel()
        stream?.release()
        stream = null
        player.onPlaybackEnded = {}
        player.dispose()
    }

    private data class Position(val seconds: Double, val duration: Double, val watched: Boolean, val at: Instant)

    /** A track the user picked, as the stream names it, to find again in a stream opened anew. */
    private data class TrackChoice(val language: String?, val label: String?)

    private companion object {
        fun Double.millis(): Long = (this * 1_000).toLong().coerceAtLeast(0)

        /**
         * What the error card says, [again] for an error that follows another. A single codec error can pass: hls.js
         * calls any media error one, and the next try may open with other sound.
         */
        fun VideoPlayerError.kind(again: Boolean): PlaybackFailure = when (this) {
            is VideoPlayerError.NetworkError -> PlaybackFailure.OFFLINE
            is VideoPlayerError.CodecError -> if (again) PlaybackFailure.FORMAT else PlaybackFailure.STREAM
            else -> PlaybackFailure.STREAM
        }
    }
}

/** How far short of the resume point the video may land and still count as there. */
internal const val RESUME_SLACK_MS = 2_000L

/** How long the cover waits for the resume seek to land before showing whatever the video shows. */
private const val RESUME_WAIT_MS = 2_000L

/** How long a seek to where playback resumes may take before it is issued again. */
internal const val RESEEK_MS = 500L

/** How long a resumed video that plays on waits for its seek to land before it opens paused instead. */
private const val RESUME_PLAY_WAIT_MS = 10_000L

/** How far before the end of what exists of a growing package a seek past it lands, so playback does not stall. */
private const val LIVE_EDGE_MS = 3_000L

private const val LIVE_RANGE_WAIT_MS = 10_000L

private const val STALL_TIMEOUT_MS = 15_000L

/**
 * [STALL_TIMEOUT_MS] for a video held to a resolution. The connection may be too slow for it, and opening the stream
 * again would throw away what arrived of the segment it waits for.
 */
private const val HELD_STALL_TIMEOUT_MS = 60_000L

/**
 * Whether a resume seek to [start] landed at [position]: close enough short of it or past it, and off the start, as
 * a dropped seek leaves the player at 0, which would otherwise pass for any [start] within [RESUME_SLACK_MS].
 */
internal fun resumeLanded(position: Long, start: Long): Boolean = position > 0 && position >= start - RESUME_SLACK_MS

/**
 * Where a retry opens: where it stood, unless the resume seek never landed, when the player may still stand where it
 * opened (often 0) and [startingPosition] is where it resumes; null on a first open.
 */
internal fun retryStart(loaded: Boolean, resumeMissed: Boolean, startingPosition: Long, position: Long): Long? = when {
    !loaded -> null
    resumeMissed -> startingPosition
    else -> position
}

/**
 * Seeks to [start] and waits up to [waitMs] for it to land ([resumeLanded]); whether it did. The frame it opened on
 * would flash before the one it resumes at, and AVPlayer starting to play first would play from the start. AVPlayer
 * drops a seek that comes before the item is ready for it, so it seeks again every [RESEEK_MS] until one lands.
 */
internal suspend fun seekUntilLanded(start: Long, waitMs: Long, seek: (Long) -> Unit, position: () -> Long): Boolean =
    withTimeoutOrNull(waitMs) {
        while (true) {
            seek(start)
            val landed = withTimeoutOrNull(RESEEK_MS) {
                snapshotFlow { position() }.first { resumeLanded(it, start) }
            }
            if (landed != null) break
        }
        true
    } ?: false
