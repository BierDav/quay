package quay.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import quay.data.model.Resolution
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.time.Clock

/** The stream cache's size unless the user picks another. */
const val DEFAULT_STREAM_CACHE_BYTES: Long = 1L shl 30

/** A video's master playlist at [url], of the package [packageId] (null when the server does not say). */
data class StreamUrl(val url: String, val packageId: String? = null)

/**
 * The server now plays another package of the video than the session's: the session fails rather than mix the two,
 * and the player opens the video again, in a new session.
 */
class StreamPackageChangedException : IllegalStateException("The server replaced the package this stream plays")

/** Observes one network request for a media segment, including prefetches. */
interface StreamTransfer {
    fun onBytes(bytes: Int)
    fun onEnd()
}

/**
 * The one place on this device that holds the files of videos, one folder per video: what the player streams and
 * what [HlsDownloads] keeps for offline playback alike. Every file a player asks for goes through it and is served
 * from disk when it is there, from a download or an earlier stream; what it fetches it saves. While a video plays it
 * fetches ahead of the playhead to the end of the video.
 *
 * Videos the user wants offline are kept ([keep]): nothing of them is dropped and they do not count toward
 * [maxBytes], so watching one fetches all of it ahead and downloads it while it plays. The rest is a cache of up to
 * [maxBytes], which makes room by dropping, in this order, videos that are no longer playing (least recently played
 * first), then whatever lies more than [keepBehindSeconds] behind the playhead, then what lies furthest ahead of it,
 * and finally the rest of what is behind: the size wins over the minute behind. Files still being written count
 * toward the size. What the player is waiting for, or asked for moments ago, stays until it could read it, so a
 * file too big to fit is served and dropped soon after.
 */
class StreamCache(
    internal val root: Path,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    val maxBytes: StateFlow<Long>,
    private val http: HlsHttp = HlsHttp(),
    private val keepBehindSeconds: Double = KEEP_BEHIND_SECONDS,
    private val retryDelaysMs: List<Long> = STREAM_RETRY_DELAYS_MS,
    /** How often the playlists of a package still being made are read again for the segments added since. */
    internal val liveReloadMs: Long = LIVE_RELOAD_MS,
    private val onMediaTransfer: ((String) -> StreamTransfer)? = null,
    /** Whether this device can play surround sound: only then it is listed to players and kept by downloads. */
    private val surround: () -> Boolean = { false },
) {
    private val lock = Mutex()
    private var index: MutableMap<String, MutableMap<String, Long>>? = null
    private val lastUsed = mutableMapOf<String, Long>()
    private val sessions = MutableStateFlow<Map<String, StreamSession>>(emptyMap())

    /** What the cache part holds: every video but the kept ones. */
    private val used = MutableStateFlow(0L)

    /** Videos kept for offline playback, which are never dropped and take no room of [maxBytes]. */
    private val kept = MutableStateFlow<Set<String>>(emptySet())

    /** Room taken by files being written now: what was set aside for each, or what it grew to. */
    private val reserved = MutableStateFlow(0L)

    /** Sessions that were closed and may still be writing, so a reopened video waits for them. */
    private val stopping = MutableStateFlow<Map<String, StreamSession>>(emptyMap())

    /** How many sessions were opened, numbering each so a late close never replaces a newer stopping one. */
    private val opened = MutableStateFlow(0L)

    /** How much the cache holds now, besides the videos kept for offline playback. */
    val usedBytes: StateFlow<Long> = used.asStateFlow()

    init {
        scope.launch(io) {
            maxBytes.drop(1).collect {
                lock.withLock { enforce(target = null) }
                sessions.value.values.forEach(StreamSession::wake)
            }
        }
    }

    /**
     * Starts caching [videoId], whose master playlist is at [masterUrl]; [refreshUrl] hands out a new one when the
     * old one expired. [packageId] names the package the server plays (null when it does not say): what is cached
     * of another package of the video is dropped, and the session fails once a new URL is of another package.
     * Set [cacheAdaptiveStreams] to false when the player needs to observe network throughput directly to select
     * between variants, and [surround] to false where the connection is too slow for surround sound
     * ([SURROUND_BANDWIDTH]): the player then has the stereo tracks alone, unless the video is kept for offline.
     * Closes any earlier session of the same video.
     */
    fun open(
        videoId: String,
        masterUrl: String,
        packageId: String? = null,
        cacheAdaptiveStreams: Boolean = true,
        surround: Boolean = true,
        refreshUrl: suspend () -> StreamUrl,
    ): StreamSession {
        require(isSafeFileName(videoId)) { "Unexpected video ID" }
        val session = StreamSession(
            this,
            videoId,
            masterUrl,
            packageId,
            cacheAdaptiveStreams,
            surround,
            refreshUrl,
            opened.updateAndGet { it + 1 },
        )
        var previous: StreamSession? = null
        sessions.update { current ->
            previous = current[videoId]
            current + (videoId to session)
        }
        val earlier = previous ?: stopping.value[videoId]
        previous?.close()
        session.start(after = earlier)
        return session
    }

    /** The open session whose player asked for [url], if any. */
    fun sessionFor(url: String): StreamSession? = sessions.value.values.firstOrNull { it.nameOf(url) != null }

    /** Empties the cache, except what open sessions are using and the videos kept for offline playback. */
    suspend fun clear() = lock.withLock {
        val index = loadIndex()
        for (videoId in index.keys.toList()) {
            if (videoId !in sessions.value && videoId !in kept.value) deleteVideo(videoId)
        }
    }

    /**
     * Keeps [videoId] for offline playback: what is cached of it stays, it takes no room of [maxBytes], and a player
     * that streams it fetches all of it ahead.
     */
    internal suspend fun keep(videoId: String) = lock.withLock {
        val index = loadIndex()
        if (videoId in kept.value) return@withLock
        kept.update { it + videoId }
        used.update { it - index[videoId].orEmpty().values.sum() }
        SystemFileSystem.createDirectories(dir(videoId))
    }

    /**
     * Stops keeping [videoId] and deletes its folder; while a player still streams it, what it has stays as part of
     * the cache instead, to make room for in its turn, without any record of the download.
     */
    internal suspend fun forget(videoId: String) = lock.withLock {
        val index = loadIndex()
        if (videoId in sessions.value || videoId in stopping.value) {
            for (marker in HlsDownloads.MARKERS) SystemFileSystem.delete(Path(dir(videoId), marker), mustExist = false)
            if (videoId in kept.value) used.update { it + index[videoId].orEmpty().values.sum() }
            kept.update { it - videoId }
            enforce(target = null)
        } else {
            // Deleted while still kept, so the bytes it never counted are not taken off the cache's.
            deleteVideo(videoId)
            kept.update { it - videoId }
        }
    }

    /** Whether [videoId] is kept for offline playback. */
    internal suspend fun isKept(videoId: String): Boolean = lock.withLock {
        loadIndex()
        videoId in kept.value
    }

    /** [isKept] without waiting, once the cache has read what is on disk. */
    internal fun keptNow(videoId: String): Boolean = videoId in kept.value

    /** Deletes every file of [videoId] but [names], such as what a player streamed that its download doesn't need. */
    internal suspend fun retain(videoId: String, names: Set<String>) = lock.withLock {
        val files = loadIndex()[videoId] ?: return@withLock
        for (name in files.keys.toList()) if (name !in names) deleteFile(videoId, name)
    }

    /**
     * Saves [name] of [videoId] unless it is saved already: [fetch] writes it to the file it is given, which becomes
     * [name] once it is complete. A player may fetch the same file meanwhile; whichever finishes last replaces it.
     * Returns the file's size.
     */
    internal suspend fun save(videoId: String, name: String, fetch: suspend (Path) -> Unit): Long {
        lock.withLock { loadIndex()[videoId]?.get(name) }?.let { return it }
        SystemFileSystem.createDirectories(dir(videoId))
        val part = Path(dir(videoId), "$name.$SAVE_PART")
        try {
            fetch(part)
            return withContext(NonCancellable) { commit(videoId, name, part, held = 0L) }
        } finally {
            SystemFileSystem.delete(part, mustExist = false)
        }
    }

    internal fun closed(session: StreamSession) {
        // Stopping first: an open() that no longer sees this session among the open ones finds it here.
        stopping.update { current ->
            val known = current[session.videoId]
            if (known != null && known.number > session.number) current else current + (session.videoId to session)
        }
        sessions.update { current -> if (current[session.videoId] === session) current - session.videoId else current }
        session.stopped.invokeOnCompletion {
            stopping.update { current ->
                if (current[session.videoId] === session) current - session.videoId else current
            }
        }
    }

    internal fun dir(videoId: String) = Path(root, videoId)

    internal suspend fun has(videoId: String, name: String): Boolean =
        lock.withLock { loadIndex()[videoId]?.containsKey(name) == true }

    /** The size of each file of [videoId] on disk, by name. */
    internal suspend fun sizes(videoId: String): Map<String, Long> =
        lock.withLock { loadIndex()[videoId].orEmpty().toMap() }

    /** Records that [videoId] started playing, so it is the last video to make room. */
    internal suspend fun touch(videoId: String) = lock.withLock {
        loadIndex().getOrPut(videoId) { mutableMapOf() }
        val now = Clock.System.now().toEpochMilliseconds()
        lastUsed[videoId] = now
        SystemFileSystem.createDirectories(dir(videoId))
        Path(dir(videoId), USED).writeText(now.toString())
    }

    /** The package whose files are cached of [videoId], when known. */
    internal suspend fun packageOf(videoId: String): String? =
        lock.withLock { Path(dir(videoId), PACKAGE).readTextOrNull()?.trim()?.ifEmpty { null } }

    /** Records that the files cached of [videoId] are of package [packageId]. */
    internal suspend fun setPackage(videoId: String, packageId: String) = lock.withLock {
        SystemFileSystem.createDirectories(dir(videoId))
        Path(dir(videoId), PACKAGE).writeTextAtomically(packageId)
    }

    /**
     * Forgets every file of [videoId]: its package changed. A kept video keeps the record that it is wanted offline,
     * and why it failed if it did, and starts over.
     */
    internal suspend fun reset(videoId: String) = lock.withLock {
        val index = loadIndex()
        if (videoId in kept.value) {
            for (file in dir(videoId).children()) {
                val record = file.name in HlsDownloads.RECORD || file.name == HlsDownloads.FAILED
                if (!record && file.name != USED) file.deleteRecursively()
            }
            index[videoId] = mutableMapOf()
        } else {
            deleteVideo(videoId)
            index[videoId] = mutableMapOf()
        }
        SystemFileSystem.createDirectories(dir(videoId))
    }

    /** Saves a playlist the session fetched itself. */
    internal suspend fun putText(videoId: String, name: String, text: String) = lock.withLock {
        val path = Path(dir(videoId), name)
        val files = loadIndex().getOrPut(videoId) { mutableMapOf() }
        SystemFileSystem.createDirectories(dir(videoId))
        path.writeTextAtomically(text)
        val size = path.sizeOrZero()
        if (videoId !in kept.value) used.update { it - (files[name] ?: 0L) + size }
        files[name] = size
    }

    /**
     * Saves [part] as [name] and accounts for it in place of the [held] bytes set aside while it was written.
     * Returns the file's size.
     */
    internal suspend fun commit(videoId: String, name: String, part: Path, held: Long): Long = lock.withLock {
        val files = loadIndex().getOrPut(videoId) { mutableMapOf() }
        val dest = Path(dir(videoId), name)
        SystemFileSystem.atomicMove(part, dest)
        val size = dest.sizeOrZero()
        reserved.update { it - held }
        if (videoId !in kept.value) used.update { it - (files[name] ?: 0L) + size }
        files[name] = size
        size
    }

    /**
     * Sets aside [bytes] for a file being written, checking and taking the room in one step. A file fetched ahead
     * of [aheadOf] seconds only takes room from what lies further ahead, and false means it must not take more; a
     * file the player waits for ([aheadOf] null) always gets it, as far as the cache can make room.
     */
    internal suspend fun reserve(bytes: Long, aheadOf: Double?): Boolean = lock.withLock {
        loadIndex()
        if (aheadOf != null && !fits(bytes, aheadOf)) return@withLock false
        reserved.update { it + bytes }
        var made = false
        try {
            enforce(target = null)
            made = true
        } finally {
            if (!made) reserved.update { it - bytes }
        }
        true
    }

    /** Gives back what was set aside for a file that was not saved. */
    internal fun release(bytes: Long) = reserved.update { it - bytes }

    /** Shrinks the cache back to its size, such as once what a player read ahead is no longer protected. */
    internal suspend fun trim() = lock.withLock { enforce(target = null) }

    private fun fits(need: Long, target: Double): Boolean {
        while (used.value + reserved.value + need > maxBytes.value) {
            val victim = victim(target) ?: return false
            victim()
        }
        return true
    }

    /** Drops what [victim] picks until the cache fits; [target] null means from each session's playhead. */
    private fun enforce(target: Double?) {
        while (used.value + reserved.value > maxBytes.value) {
            val victim = victim(target) ?: return
            victim()
        }
    }

    /** What to drop next to make room, as a function that drops it, or null when nothing may go. */
    private fun victim(target: Double?): (() -> Unit)? {
        val index = index ?: return null
        val open = sessions.value
        val keep = kept.value
        fun List<CachedSegment>.cached() =
            filter { it.videoId !in keep && index[it.videoId]?.containsKey(it.name) == true }
        val idle = index.keys.filter { it !in open && it !in keep && index[it].orEmpty().isNotEmpty() }
            .minByOrNull { lastUsed[it] ?: 0L }
        val segment = open.values.flatMap { it.evictableBehind(keepBehindSeconds).cached() }.minByOrNull { it.start }
            ?: open.values.flatMap { it.segmentsAfter(target ?: it.playheadSeconds).cached() }.maxByOrNull { it.start }
            // The size wins over the minute behind; only fetching ahead must not eat into it.
            ?: open.values.takeIf { target == null }?.flatMap { it.unprotectedSegments().cached() }
                ?.minByOrNull { it.start }
        return when {
            idle != null -> {
                { deleteVideo(idle) }
            }

            segment != null -> {
                { deleteFile(segment.videoId, segment.name) }
            }

            else -> null
        }
    }

    // Each deletes from disk first, so a deletion that fails leaves the file indexed to be dropped again later.
    private fun deleteFile(videoId: String, name: String) {
        if (index?.get(videoId)?.containsKey(name) != true) return
        SystemFileSystem.delete(Path(dir(videoId), name), mustExist = false)
        val size = index?.get(videoId)?.remove(name) ?: return
        if (videoId !in kept.value) used.update { it - size }
    }

    private fun deleteVideo(videoId: String) {
        dir(videoId).deleteRecursively()
        val size = index?.remove(videoId)?.values?.sum() ?: 0L
        lastUsed.remove(videoId)
        if (videoId !in kept.value) used.update { it - size }
    }

    /** What is on disk, read once; unfinished files from before are dropped. */
    private fun loadIndex(): MutableMap<String, MutableMap<String, Long>> {
        index?.let { return it }
        val loaded = mutableMapOf<String, MutableMap<String, Long>>()
        val wanted = mutableSetOf<String>()
        for (dir in root.children()) {
            if (!dir.isDirectory() || !isSafeFileName(dir.name)) continue
            val files = mutableMapOf<String, Long>()
            for (file in dir.children()) {
                when {
                    file.name.endsWith(".part") -> SystemFileSystem.delete(file, mustExist = false)
                    isSafeFileName(file.name) -> files[file.name] = file.sizeOrZero()
                }
            }
            loaded[dir.name] = files
            lastUsed[dir.name] = Path(dir, USED).readTextOrNull()?.trim()?.toLongOrNull() ?: 0L
            if (HlsDownloads.isWanted(dir)) wanted += dir.name
        }
        index = loaded
        kept.update { it + wanted }
        used.value = loaded.filterKeys { it !in kept.value }.values.sumOf { it.values.sum() }
        return loaded
    }

    internal fun launchIn(session: StreamSession, block: suspend CoroutineScope.() -> Unit) =
        session.scope.launch(io, block = block)

    internal fun <T> asyncIn(session: StreamSession, block: suspend CoroutineScope.() -> T): Deferred<T> =
        session.scope.async(io, start = CoroutineStart.LAZY, block = block)

    internal fun newSessionScope() = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    internal suspend fun fetchFile(url: String, dest: Path, onBytes: suspend (Int) -> Unit) =
        http.file(url, dest, onBytes)

    internal suspend fun fetchText(url: String) = http.text(url)

    /** The master playlist at [url], with the surround sound this device can play if it is [wanted]. */
    internal suspend fun fetchMaster(url: String, wanted: Boolean) = http.text(masterAddress(url, wanted && surround()))

    /** What to download for [url], a video's master playlist. */
    internal suspend fun fetchPackage(http: HlsHttp, url: String) = HlsPackage.fetch(http, url, surround())

    internal fun beginMediaTransfer(url: String): StreamTransfer? = onMediaTransfer?.invoke(url)

    internal val retries get() = retryDelaysMs

    private companion object {
        const val USED = ".used"
        const val PACKAGE = ".package"

        /** How a file saved through [save] is named while it is written, apart from a player's fetch of it. */
        const val SAVE_PART = "save.part"
        const val KEEP_BEHIND_SECONDS = 60.0
        const val LIVE_RELOAD_MS = 1_000L
        val STREAM_RETRY_DELAYS_MS = listOf(500L, 1_000L, 2_000L, 4_000L)
    }
}

/** How far apart two segments may end and start and still join into one span, for rounding in their times. */
private const val SPAN_JOIN_SECONDS = 0.05

/** The spans of the timeline that [segments], in order of their start, cover. */
private fun spans(segments: List<CachedSegment>): List<ClosedFloatingPointRange<Double>> {
    val joined = mutableListOf<ClosedFloatingPointRange<Double>>()
    for (segment in segments) {
        val last = joined.lastOrNull()
        if (last != null && segment.start <= last.endInclusive + SPAN_JOIN_SECONDS) {
            joined[joined.lastIndex] = last.start..maxOf(last.endInclusive, segment.end)
        } else {
            joined += segment.start..segment.end
        }
    }
    return joined
}

/** Where both [a] and [b], each in order and apart, cover the timeline. */
private fun overlap(
    a: List<ClosedFloatingPointRange<Double>>,
    b: List<ClosedFloatingPointRange<Double>>,
): List<ClosedFloatingPointRange<Double>> {
    val both = mutableListOf<ClosedFloatingPointRange<Double>>()
    var i = 0
    var j = 0
    while (i < a.size && j < b.size) {
        val start = maxOf(a[i].start, b[j].start)
        val end = minOf(a[i].endInclusive, b[j].endInclusive)
        if (start < end) both += start..end
        if (a[i].endInclusive < b[j].endInclusive) i++ else j++
    }
    return both
}

/** A segment of a playing video, by its file name and where it sits on the timeline. */
internal data class CachedSegment(
    val videoId: String,
    val name: String,
    val playlist: String,
    val start: Double,
    val end: Double,
)

/**
 * One video playing through the [StreamCache]. The player reads every file through [file], by the name it has in
 * the server's flat package folder; [position] tells the cache where the playhead is.
 *
 * A package the server still makes ([live]) has playlists that grow until they end: the session reads them again
 * whenever the player asks for one and every [StreamCache.liveReloadMs], and fetches ahead only what they list, so
 * segments that do not exist yet are never asked for.
 */
class StreamSession internal constructor(
    private val cache: StreamCache,
    val videoId: String,
    private val masterUrl: String,
    private val packageId: String?,
    private val cacheAdaptiveStreams: Boolean,
    private val surround: Boolean,
    private val refreshUrl: suspend () -> StreamUrl,
    /** The order sessions were opened in. */
    internal val number: Long,
) {
    internal val scope = cache.newSessionScope()
    private val job: Job get() = scope.coroutineContext[Job]!!

    /** Done once this session and every earlier one of the same video stopped writing to its folder. */
    internal val stopped: CompletableJob = Job()
    private val directory = masterUrl.substringBefore('#').substringBefore('?').substringBeforeLast('/')
    private val refreshLock = Mutex()

    @Volatile private var baseUrl = masterUrl

    /** The master playlist when this session hands playback directly to the player. */
    @Volatile private var directMaster: HlsMaster? = null

    /** Peak bandwidth of Quay’s smaller variant when this session hands playback directly to the player. */
    val directFallbackBandwidth: Long? get() = directMaster?.fallbackBandwidth

    /** Whether the player gets surround sound when this session hands playback directly to it. */
    val directSurround: Boolean
        get() = directMaster?.variants.orEmpty().any { it.audioGroup == Hls.SURROUND_GROUP }

    /** The resolutions the player picks from when this session hands playback directly to it. */
    val directResolutions: Set<Resolution>
        get() = directMaster?.variants.orEmpty().mapNotNull { it.resolution }.toSet()

    /** Set once the server plays another package of the video: no URL of this session's package is left. */
    @Volatile private var packageChanged = false
    private val ready = CompletableDeferred<Boolean>()
    private val playhead = MutableStateFlow(0.0)

    internal val playheadSeconds: Double get() = playhead.value
    private val requested = MutableStateFlow<Set<String>>(emptySet())
    private val changes = MutableStateFlow(0L)
    private val inflight = MutableStateFlow<Map<String, Deferred<Path>>>(emptyMap())

    /** When the player last asked for each file, in epoch milliseconds. */
    private val recent = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Files a player waits for now, with how many requests wait for each. */
    private val pinned = MutableStateFlow<Map<String, Int>>(emptyMap())

    /**
     * Files fetching ahead failed on lately, with when (epoch milliseconds) to try them again: until then the workers
     * fetch the files after them, so one segment the server can't serve holds back none of the rest.
     */
    private val failedAhead = MutableStateFlow<Map<String, Long>>(emptyMap())

    @Volatile private var segments: List<CachedSegment> = emptyList()

    @Volatile private var inits: Map<String, List<String>> = emptyMap()

    /** Every media playlist as last read, by name. */
    @Volatile private var media: Map<String, HlsMediaPlaylist> = emptyMap()

    /** Whether a playlist of the package has not ended: the server still makes it. */
    @Volatile var live: Boolean = false
        private set

    /**
     * Whether the video is kept for offline playback: the player then gets the master playlist of what the download
     * keeps ([HlsDownloads.ENTRY]), so every file it plays is one the download needs.
     */
    @Volatile private var offline = false

    /**
     * Whether the video was kept when this session opened: then it saves all of it, without room limits. A
     * session that opened before its download started stays within the cache's size.
     */
    @Volatile private var savesAll = false

    /** The playlists of the package's variants that hold only the picture, their sound in a playlist of its own. */
    @Volatile private var videoPlaylists: Set<String> = emptySet()

    /**
     * The package's media playlists by the kind of track they carry: its variants (the picture, or picture and sound
     * in one), then its audio renditions. The player plays one of each kind at a time, so a moment of the video is on
     * disk once one playlist of every kind has it.
     */
    @Volatile private var trackKinds: List<Set<String>> = emptyList()

    /** The resolution of each of the package's variants that states one, by its playlist. */
    @Volatile private var resolutions: Map<String, Resolution> = emptyMap()

    /** Whether the player shows the picture, so the video is fetched ahead too; see [fetchVideo]. */
    @Volatile private var videoWanted = true

    /** The only resolution to fetch ahead, or null for each the player asks for; see [fetchResolution]. */
    @Volatile private var resolutionWanted: Resolution? = null
    private val reloadLock = Mutex()

    /** The master playlist's name; the player opens the video at this name. */
    val entryName: String = masterUrl.substringBefore('#').substringBefore('?').substringAfterLast('/')
        .takeIf(::isSafeFileName) ?: "master.m3u8"

    /** Starts once [after], an earlier session of the same video, stopped writing to its folder. */
    @Suppress("TooGenericExceptionCaught") // Which failures may pass is isTransientDownloadFailure's to say.
    internal fun start(after: StreamSession?) {
        job.invokeOnCompletion {
            if (after == null) stopped.complete() else after.stopped.invokeOnCompletion { stopped.complete() }
        }
        cache.launchIn(this) {
            after?.stopped?.join()
            try {
                ready.complete(prepare())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (changed: StreamPackageChangedException) {
                // The server plays another package now: the player opens it anew, with its own URL and package, not
                // this one's URL directly.
                ready.completeExceptionally(changed)
            } catch (failure: Exception) {
                // Offline or a busy server: the player tries again with a new session. Anything else means the
                // package can't be read, and the player streams it directly.
                if (isTransientDownloadFailure(failure)) ready.completeExceptionally(failure) else ready.complete(false)
            }
        }
        repeat(PREFETCH_WORKERS) { cache.launchIn(this) { prefetch() } }
        cache.launchIn(this) { followLive() }
    }

    /**
     * Whether the cache can serve this video; false when its package could not be read, so play it directly. Throws
     * what stopped it from reading the package when that may pass (no network, a busy server), and
     * [StreamPackageChangedException] when the server replaced the package meanwhile: open it again later, with a
     * new URL.
     */
    suspend fun awaitReady(): Boolean = ready.await()

    /** The current playback URL if this session serves media directly, including any refresh during preparation. */
    suspend fun directUrl(): String? = if (awaitReady()) null else baseUrl

    /** [awaitReady], but false rather than a failure: whether there is anything to fetch ahead. */
    private suspend fun readyToFetch(): Boolean = try {
        awaitReady()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /**
     * Whether to fetch the video ahead, or only the sound and subtitles, such as while the player plays only the
     * sound with the screen off. A package whose video and sound share one playlist is fetched whole either way.
     */
    fun fetchVideo(wanted: Boolean) {
        if (videoWanted == wanted) return
        videoWanted = wanted
        wake()
    }

    /** Fetches only the picture in [resolution] ahead, which the player is held to; null for each it asks for. */
    fun fetchResolution(resolution: Resolution?) {
        if (resolutionWanted == resolution) return
        resolutionWanted = resolution
        if (resolution != null) cache.launchIn(this) { cancelLargerSegments(resolution) }
        wake()
    }

    /**
     * All workers can be waiting for large segments. Free them for the smaller picture, leaving
     * any file the player is actually reading alone. Serialize with the next prefetch pick.
     */
    private suspend fun cancelLargerSegments(resolution: Resolution) = pickLock.withLock {
        if (resolutionWanted != resolution) return@withLock
        for ((name, fetch) in inflight.value) {
            val playlist = segments.firstOrNull { it.name == name }?.playlist ?: continue
            val quality = resolutions[playlist]
            if (quality != null && quality > resolution && name !in pinned.value) fetch.cancel(Superseded())
        }
    }

    /** The playlists the player asked for whose files it still plays. */
    private fun wantedPlaylists(): Set<String> = requested.value.filterTo(mutableSetOf()) {
        it !in videoPlaylists ||
            (videoWanted && (resolutionWanted == null || resolutions[it] == resolutionWanted))
    }

    /**
     * The parts of the video's timeline on disk, in seconds and in order: where every kind of track the player plays
     * has a cached segment of a playlist it asked for, the picture only while it shows. Of a kind it asked for none
     * of yet, such as right after it opened, any playlist counts. Subtitles do not count.
     */
    suspend fun cachedSeconds(): List<ClosedFloatingPointRange<Double>> {
        val cached = cache.sizes(videoId)
        val wanted = wantedPlaylists()
        val playing = videoWanted
        val kinds = trackKinds.map { kind ->
            val playable = kind.filter { playing || it !in videoPlaylists }
            playable.filter { it in wanted }.ifEmpty { playable }
        }.filter { it.isNotEmpty() }
        if (kinds.isEmpty()) return emptyList()
        val timeline = segments
        return kinds.map { kind -> spans(timeline.filter { it.playlist in kind && it.name in cached }) }
            .reduce(::overlap)
    }

    /** Tells the cache where the playhead is now. */
    fun position(seconds: Double) {
        val previous = playhead.value
        playhead.value = seconds
        if (abs(previous - seconds) >= 1.0) wake()
    }

    internal fun wake() = changes.update { it + 1 }

    /** Stops fetching ahead; what is on disk stays for the next time, until the cache needs the room. */
    fun close() {
        if (!isClosed.compareAndSet(expect = false, update = true)) return
        scope.cancel()
        cache.closed(this)
    }

    private val isClosed = MutableStateFlow(false)

    /** The name of [url] in this video's folder when the player asks for it through this session, else null. */
    fun nameOf(url: String): String? {
        val clean = url.substringBefore('#').substringBefore('?')
        if (clean.substringBeforeLast('/') != directory) return null
        return clean.substringAfterLast('/').takeIf(::isSafeFileName)
    }

    /** The file [name] of this video, from the cache or fetched now. */
    suspend fun file(name: String): Path {
        require(isSafeFileName(name)) { "Unexpected file name" }
        check(awaitReady()) { "The stream could not be cached" }
        if (name.endsWith(".m3u8") && name !in requested.value) {
            requested.update { it + name }
            wake()
        }
        // A player reads the playlists of a package still being made again and again, for what was added since.
        if (live && name.endsWith(".m3u8")) reloadForPlayer(name)
        // What the player asks for stays while it is fetched and a while after, until the player read it, even
        // ahead of where the playhead is.
        pinned.update { it + (name to (it[name] ?: 0) + 1) }
        try {
            val stored = if (offline && name == entryName) HlsDownloads.ENTRY else name
            if (cache.has(videoId, stored)) return Path(cache.dir(videoId), stored)
            while (true) {
                try {
                    return fetch(name)
                } catch (_: Superseded) {
                    // This request joined a prefetch just as it was cancelled. Retry with the file pinned.
                } catch (_: NoRoomException) {
                    // It was being fetched ahead and stopped for room; now that the player waits for it, it gets it.
                }
            }
        } finally {
            val now = Clock.System.now().toEpochMilliseconds()
            recent.update { current -> current.filterValues { now - it < PROTECT_MS } + (name to now) }
            pinned.update { current ->
                val count = (current[name] ?: 1) - 1
                if (count > 0) current + (name to count) else current - name
            }
        }
    }

    /** Reads the package's playlists from the server; a package that changed since it was cached starts over. */
    private suspend fun prepare(): Boolean {
        val masterText = fetchMaster()
        val playlists = mutableMapOf(entryName to masterText)
        val kept = cache.isKept(videoId)
        if (Hls.isMaster(masterText)) {
            val master = Hls.parseMaster(masterText)
            // A kept video plays the one variant its download keeps, through the cache, which saves it as it plays.
            if (!cacheAdaptiveStreams && master.videoRenditions > 1 && !kept) {
                directMaster = master
                return false
            }
            val refs = (master.variants.map { it.uri } + master.renditions.map { it.uri }).distinct()
            if (!refs.all(::isSafeFileName)) return false
            videoPlaylists = master.variants.filter { it.audioGroup != null }.map { it.uri }.toSet()
            resolutions =
                master.variants.mapNotNull { variant -> variant.resolution?.let { variant.uri to it } }.toMap()
            trackKinds = listOf(
                master.variants.map { it.uri }.toSet(),
                master.renditions.filter { it.type == "AUDIO" }.map { it.uri }.toSet(),
            )
            // All at once: a film in many languages, each in stereo and surround, has dozens.
            playlists += coroutineScope {
                refs.map { ref -> async { ref to withFreshUrl { cache.fetchText(resolveUrl(it, ref)) } } }.awaitAll()
            }
        } else {
            trackKinds = listOf(setOf(entryName))
        }
        if (changedSinceCached(playlists)) cache.reset(videoId)
        if (packageId != null) cache.setPackage(videoId, packageId)
        cache.touch(videoId)
        savesAll = kept
        offline = kept && Hls.isMaster(masterText)
        val parsed = save(playlists) ?: return false
        adopt(parsed)
        return true
    }

    /** Saves [playlists] and reads their media playlists; null when one names a file outside the package's folder. */
    private suspend fun save(playlists: Map<String, String>): Map<String, HlsMediaPlaylist>? {
        val parsed = mutableMapOf<String, HlsMediaPlaylist>()
        for ((name, text) in playlists) {
            if (name == entryName) saveMaster(text) else cache.putText(videoId, name, text)
            if (name == entryName && Hls.isMaster(text)) continue
            val playlist = Hls.parseMedia(text)
            if (!playlist.isSafe()) return null
            parsed[name] = playlist
        }
        return parsed
    }

    /**
     * Whether what is cached of the video is of another package than [playlists]. Files of another package (a new
     * packaging attempt, which may reuse the names) are never mixed in; a growing playlist continues only within the
     * package that made it.
     */
    private suspend fun changedSinceCached(playlists: Map<String, String>): Boolean {
        val dir = cache.dir(videoId)
        val cachedPackage = cache.packageOf(videoId)
        val samePackage = packageId != null && cachedPackage == packageId
        // A folder with no package on record, such as a download from before Quay noted it, holds the same package
        // when its playlists are the same.
        val otherPackage = cachedPackage != null && cachedPackage != packageId
        return otherPackage || playlists.any { (name, text) ->
            Path(dir, name).readTextOrNull()?.let { if (samePackage) !Hls.continues(it, text) else it != text } == true
        }
    }

    private fun HlsMediaPlaylist.isSafe() = (initUris + segments.map { it.uri }).all(::isSafeFileName)

    private suspend fun fetchMaster(): String {
        val wanted = surround || cache.isKept(videoId)
        return withFreshUrl { cache.fetchMaster(resolveUrl(it, entryName), wanted) }
    }

    /** Saves the master playlist, and for a kept video the one of what its download keeps, which the player gets. */
    private suspend fun saveMaster(text: String) {
        cache.putText(videoId, entryName, text)
        if (offline) cache.putText(videoId, HlsDownloads.ENTRY, HlsPackage.offlineEntry(text))
    }

    /** Takes [playlists] as the package's timeline, and whether it is [live]. */
    private fun adopt(playlists: Map<String, HlsMediaPlaylist>) {
        media = playlists
        segments = playlists.flatMap { (name, playlist) ->
            playlist.segments.map { CachedSegment(videoId, it.uri, name, it.startSeconds, it.endSeconds) }
        }.sortedWith(compareBy({ it.start }, { it.playlist }))
        inits = playlists.mapValues { it.value.initUris }
        live = playlists.values.any { !it.ended }
    }

    /** Reads the playlists of a package still being made again, until they all ended. */
    @Suppress("TooGenericExceptionCaught") // A failed read is tried again at the next turn.
    private suspend fun followLive() {
        if (!readyToFetch()) return
        while (currentScopeActive() && live) {
            delay(cache.liveReloadMs)
            try {
                reload(media.keys)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Played from what is cached until the server answers again.
            }
        }
    }

    /** Reads [name] again for the player; a failure serves what is cached, as a player tolerates a stale one. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun reloadForPlayer(name: String) {
        try {
            if (name == entryName) {
                saveMaster(fetchMaster())
            } else {
                reload(listOf(name))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (changed: StreamPackageChangedException) {
            // The player stops at this package's end otherwise; failing lets it open the new one.
            throw changed
        } catch (_: Exception) {
            // What is cached stays.
        }
    }

    /** Reads the media playlists [names] again and takes what they list now. */
    private suspend fun reload(names: Collection<String>) = reloadLock.withLock {
        val updated = media.toMutableMap()
        for (name in names) {
            val text = withFreshUrl { cache.fetchText(resolveUrl(it, name)) }
            val playlist = Hls.parseMedia(text)
            if (!playlist.isSafe()) continue
            cache.putText(videoId, name, text)
            updated[name] = playlist
        }
        val wasLive = live
        adopt(updated)
        if (wasLive && !live) {
            // The finished package's master playlist names its subtitles too.
            saveMaster(fetchMaster())
        }
        wake()
    }

    /** Makes sure two workers fetching ahead never pick the same file. */
    private val pickLock = Mutex()

    /**
     * Fetches what comes next after the playhead, to the end of the video, while the cache has room. Several of
     * these run at once: the server reads some segments from slow storage, a few seconds before the first byte
     * and well under the video's bitrate, so one fetch at a time lets the player run dry behind a single one.
     */
    @Suppress("TooGenericExceptionCaught") // A failed fetch ahead is tried again later; playback asks on its own.
    private suspend fun prefetch() {
        // Without the package's playlists there is nothing to fetch; the player opens a new session.
        if (!readyToFetch()) return
        while (currentScopeActive()) {
            val seen = changes.value
            // Picked and marked in flight in one step, so the next worker picks the file after it.
            val next = pickLock.withLock {
                cache.trim()
                // In flight before the cache: a fetch is on disk before it leaves the flight, so one of the two has it.
                val now = Clock.System.now().toEpochMilliseconds()
                val busy = inflight.value.keys + failedAhead.value.filterValues { it > now }.keys
                nextMissing(cache.sizes(videoId), busy)?.let { (name, _) -> name to startFetch(name) }
            }
            if (next == null) {
                // Also look again once what the player just read is no longer protected.
                withTimeoutOrNull(PROTECT_MS) { changes.first { it != seen } }
                continue
            }
            val (name, fetch) = next
            try {
                fetch.await()
                failedAhead.update { it - name }
            } catch (_: Superseded) {
                // Only this fetch was cancelled. Pick the next segment at the new resolution.
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: NoRoomException) {
                withTimeoutOrNull(PROTECT_MS) { changes.first { it != seen } }
            } catch (_: Exception) {
                // Tried again in a while, for as long as the video plays; the other workers carry on past it.
                failedAhead.update { it + (name to Clock.System.now().toEpochMilliseconds() + PREFETCH_RETRY_MS) }
                delay(PREFETCH_RETRY_MS)
            }
        }
    }

    private fun currentScopeActive() = scope.isActive

    /**
     * The nearest file at or after the playhead that is not cached yet, of the renditions the player uses: no video
     * while only the sound plays, and only that in the resolution it is held to.
     */
    private fun nextMissing(cached: Map<String, Long>, busy: Set<String>): Pair<String, Double>? {
        val wanted = wantedPlaylists()
        val position = playhead.value
        wanted.flatMap { inits[it].orEmpty() }.firstOrNull { it !in cached && it !in busy }?.let {
            return it to
                INIT_START
        }
        return segments.firstOrNull {
            it.playlist in wanted && it.end > position && it.name !in cached &&
                it.name !in busy
        }
            ?.let { it.name to it.start }
    }

    /** The largest segment saved so far, so fetching the next one does not take the cache past its size. */
    @Volatile private var largestSegment = 0L

    private suspend fun segmentBytesEstimate(): Long {
        if (largestSegment == 0L) {
            val cached = cache.sizes(videoId)
            largestSegment = segments.maxOfOrNull { cached[it.name] ?: 0L } ?: 0L
        }
        return largestSegment
    }

    /** Segments the cache may drop: more than [keepBehind] seconds behind the playhead, or of unused renditions. */
    internal fun evictableBehind(keepBehind: Double): List<CachedSegment> {
        val wanted = requested.value
        val limit = playhead.value - keepBehind
        val keep = protectedNames()
        return segments.filter {
            (it.end < limit || (wanted.isNotEmpty() && it.playlist !in wanted)) && it.name !in keep
        }
    }

    /** What the player asked for moments ago and may not have read yet. */
    private fun protectedNames(): Set<String> {
        // Pins first: [file] records the grace before it unpins, so one of the two always holds the name.
        val pins = pinned.value.keys
        val now = Clock.System.now().toEpochMilliseconds()
        return recent.value.filterValues { now - it < PROTECT_MS }.keys + pins
    }

    /** Every segment the player is not waiting for and did not ask for moments ago. */
    internal fun unprotectedSegments(): List<CachedSegment> {
        val keep = protectedNames()
        return segments.filter { it.name !in keep }
    }

    internal fun segmentsAfter(target: Double): List<CachedSegment> {
        val keep = protectedNames()
        return segments.filter { it.start > target && it.name !in keep }
    }

    private suspend fun fetch(name: String): Path = startFetch(name).await()

    /** Starts fetching [name], or joins the fetch already running for it. */
    private fun startFetch(name: String): Deferred<Path> {
        val created = cache.asyncIn(this) { download(name) }
        var winner: Deferred<Path>? = null
        inflight.update { current ->
            val running = current[name]?.takeIf { !it.isCompleted }
            winner = running ?: created
            if (running != null) current else current + (name to created)
        }
        val chosen = winner!!
        if (chosen !== created) {
            created.cancel()
        } else {
            created.invokeOnCompletion {
                inflight.update { current ->
                    if (current[name] ===
                        created
                    ) {
                        current - name
                    } else {
                        current
                    }
                }
            }
            created.start()
        }
        return chosen
    }

    private suspend fun download(name: String): Path {
        val dir = cache.dir(videoId)
        val part = Path(dir, "$name.part")
        val dest = Path(dir, name)
        val segment = segments.firstOrNull { it.name == name }
        val start = segment?.start ?: INIT_START
        // Another fetch of it may have finished since the caller last looked: fetch it only once.
        if (cache.has(videoId, name)) return dest

        // Fetched ahead, it may only take room it has; what the player waits for always gets it. A kept video that
        // plays what its download keeps takes no room of the cache, for as long as it stays kept: all of it is saved.
        suspend fun reserve(bytes: Long) = cache.reserve(bytes, start.takeIf { name !in pinned.value })
        val limited = !savesAllNow()
        var held = 0L
        var saved = false
        try {
            if (limited) {
                val estimate = segmentBytesEstimate()
                if (!reserve(estimate)) throw NoRoomException()
                held = estimate
            }
            retryTransient(::isTransientDownloadFailure, cache.retries) {
                var written = 0L
                withFreshUrl { url ->
                    written = 0L
                    val fileUrl = resolveUrl(url, name)
                    val transfer = segment?.let { cache.beginMediaTransfer(fileUrl) }
                    try {
                        cache.fetchFile(fileUrl, part) { bytes ->
                            transfer?.onBytes(bytes)
                            written += bytes
                            if (limited && written > held) {
                                if (!reserve(written - held)) {
                                    if (written > largestSegment) largestSegment = written
                                    throw NoRoomException()
                                }
                                held = written
                            }
                        }
                    } finally {
                        transfer?.onEnd()
                    }
                }
            }
            // A finished file is saved even if the session stops now, so it never sits on disk unaccounted.
            val size = withContext(NonCancellable) { cache.commit(videoId, name, part, held) }
            saved = true
            if (segments.any { it.name == name } && size > largestSegment) largestSegment = size
        } finally {
            if (!saved) {
                SystemFileSystem.delete(part, mustExist = false)
                cache.release(held)
            }
        }
        // A player may read further ahead than the cache holds; what it read already sits in its own buffer.
        cache.trim()
        return dest
    }

    /** Whether this session saves all of the video, without room limits: it is kept, and was when it opened. */
    private fun savesAllNow() = savesAll && cache.keptNow(videoId)

    /** Runs [block] with the current master URL, and once more with a new one if the server refused the old one. */
    private suspend fun <T> withFreshUrl(block: suspend (String) -> T): T {
        val url = baseUrl
        return try {
            block(url)
        } catch (refused: DownloadHttpException) {
            if (refused.status !in EXPIRED) throw refused
            block(refresh(url))
        }
    }

    private suspend fun refresh(seen: String): String = refreshLock.withLock {
        if (packageChanged) throw StreamPackageChangedException()
        if (baseUrl == seen) {
            val fresh = refreshUrl()
            if (packageId != null && fresh.packageId != packageId) {
                packageChanged = true
                throw StreamPackageChangedException()
            }
            baseUrl = fresh.url
        }
        baseUrl
    }

    private class Superseded : CancellationException("Prefetch switched to a smaller picture")

    /** A file fetched ahead stopped because the cache has no room for it. */
    private class NoRoomException : Exception("No room in the stream cache")

    private companion object {
        const val INIT_START = -1.0
        const val PREFETCH_RETRY_MS = 5_000L
        const val PROTECT_MS = 10_000L

        /** How many files are fetched ahead at once. */
        const val PREFETCH_WORKERS = 4
        val EXPIRED = setOf(401, 403, 404, 410)
    }
}
