package quay.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock

/** Where one download stands. */
enum class DownloadStatus {
    /** Waiting for the download before it to finish. */
    QUEUED,

    DOWNLOADING,

    /** Paused while a player streams from the server. */
    WAITING_FOR_STREAM,

    /** Paused until the device is on an unmetered network, as the user asked. */
    WAITING_FOR_UNMETERED,

    /** Stopped; [DownloadState.error] says why. What it got so far stays for a retry. */
    FAILED,

    DONE,
}

/** One download as the Downloads page and notifications show it. */
data class DownloadState(
    val status: DownloadStatus,
    val progress: Float,
    val label: String = "",
    val error: String? = null,
    val bytesPerSecond: Long = 0L,
    /** Where it waits in the queue; see [DownloadOrder]. */
    val order: DownloadOrder? = null,
    /** What it saved so far, while it is not done. */
    val bytes: Long = 0L,
    /** About how big it is once done, from the playlist's bit rate and duration; 0 while that is not known. */
    val totalBytes: Long = 0L,
) {
    val done: Boolean get() = status == DownloadStatus.DONE
}

/**
 * Downloads whole HLS packages for offline playback, the same way on every platform: the master playlist, the
 * best video variant, every audio track and subtitle, and each playlist's init section and segments. A finished
 * download is a folder that plays from [localPlaylist] without the server.
 *
 * Downloads live in [cache], the one store of video files on the device: a download is a video the cache keeps.
 * What a player streamed of the video is not fetched again, and a player that streams a video being downloaded
 * plays what the download saved and saves the rest as it plays.
 *
 * Downloads run one at a time through [gate], in the order it picks (shows take turns, each with its next
 * episode), pause while a player streams or (if [pauseOnMetered]) on a metered network, retry dropped connections,
 * and resume where they stopped. A failure keeps the download listed with its reason until it is retried or removed.
 * Downloads the app was quit in the middle of carry on once it starts again ([resumeInterrupted]).
 */
@Suppress("TooManyFunctions")
class HlsDownloads(
    /** Where the files of every video are, streamed or downloaded. */
    private val cache: StreamCache,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    /** A fresh, expiring URL of the video's master playlist, and its package. */
    private val streamUrl: suspend (videoId: String) -> StreamUrl,
    private val pauseOnMetered: StateFlow<Boolean>,
    private val isMetered: () -> Boolean,
    val gate: DownloadGate = DownloadGate(),
    private val http: HlsHttp = HlsHttp(),
    private val retryDelaysMs: List<Long> = DOWNLOAD_RETRY_DELAYS_MS,
    private val meteredRecheckMs: Long = METERED_RECHECK_MS,
    /**
     * Whether the network is metered, as the platform reports each change; when given, it replaces asking
     * [isMetered] every [meteredRecheckMs], so a download paused for a metered network wakes nothing until the
     * network changes.
     */
    private val meteredUpdates: StateFlow<Boolean>? = null,
) {
    private val states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    private val jobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val removals = MutableStateFlow<Map<String, CompletableJob>>(emptyMap())

    /** How often each video was removed, so a scan of the disk from before a removal does not list it again. */
    private val removed = MutableStateFlow<Map<String, Int>>(emptyMap())
    private var meteredCheckedAt = 0L
    private var metered = false

    /** Every download Quay knows of, by video ID: running, waiting, failed or done. */
    val downloads: StateFlow<Map<String, DownloadState>> = states.asStateFlow()

    /** Whether any download is queued or running, so the app keeps itself alive in the background. */
    val running: StateFlow<Boolean> = jobs.map { it.isNotEmpty() }.stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * Whether a download is fetching now, or about to, rather than queued or waiting for a player or an unmetered
     * network: only then does it need the CPU kept awake.
     */
    val transferring: StateFlow<Boolean> =
        states.map { all -> all.values.any { it.status == DownloadStatus.DOWNLOADING } }
            .stateIn(scope, SharingStarted.Eagerly, false)

    private val root: Path get() = cache.root

    private fun dir(videoId: String) = cache.dir(videoId)

    /** The playlist a finished download plays from, or null while it is not complete. */
    fun localPlaylist(videoId: String): Path? {
        require(isSafeFileName(videoId)) { "Unexpected video ID" }
        val dir = dir(videoId)
        return Path(dir, ENTRY).takeIf { Path(dir, COMPLETE).exists() && it.exists() }
    }

    fun sizeBytes(videoId: String): Long = dir(videoId).sizeRecursively()

    /**
     * Starts downloading [videoId], or continues where it stopped; [label] names it in notifications, and [order]
     * places it in the queue (by default where it was queued before, or as a show of its own).
     */
    fun enqueue(videoId: String, label: String? = null, order: DownloadOrder? = null) {
        if (!isSafeFileName(videoId)) return
        lateinit var ticket: DownloadTicket
        val job = scope.launch(io, start = CoroutineStart.LAZY) { run(videoId, ticket) }
        var added = false
        jobs.update { current ->
            // Not finished rather than active: a job another enqueue registered stays inactive until it starts.
            added = current[videoId]?.isCompleted != false
            if (added) current + (videoId to job) else current
        }
        if (!added) {
            job.cancel()
            return
        }
        var queuedOrder = DownloadOrder(videoId)
        states.update { current ->
            val known = current[videoId]
            queuedOrder = order ?: known?.order ?: DownloadOrder(videoId)
            if (known?.done == true) return@update current
            current +
                (
                    videoId to DownloadState(
                        DownloadStatus.QUEUED,
                        known?.progress ?: 0f,
                        label ?: known?.label.orEmpty(),
                        order = queuedOrder,
                        bytes = known?.bytes ?: 0L,
                        totalBytes = known?.totalBytes ?: 0L,
                    )
                    )
        }
        ticket = gate.join(queuedOrder)
        job.invokeOnCompletion {
            jobs.forget(videoId, job)
            gate.leave(ticket)
        }
        job.start()
    }

    /**
     * Starts a failed download again where it stopped, in the place in the queue it had, or at [order] if it has
     * none (such as one that stopped before Quay kept its order).
     */
    fun retry(videoId: String, order: DownloadOrder? = null) =
        enqueue(videoId, order = downloads.value[videoId]?.order ?: order)

    /**
     * Stops [videoId] and deletes what it downloaded. A download enqueued again meanwhile starts once the deletion
     * finished, so it never writes into the folder being deleted.
     */
    fun remove(videoId: String) {
        if (!isSafeFileName(videoId)) return
        // Done once the folder is gone. Published before the download is let go, so one enqueued from now on waits
        // for the deletion; a plain Job, as joining it must not start anything.
        val removal = Job()
        var earlier: Job? = null
        removals.update { current ->
            earlier = current[videoId]
            current + (videoId to removal)
        }
        removal.invokeOnCompletion { removals.forget(videoId, removal) }
        var running: Job? = null
        jobs.update { current ->
            running = current[videoId]
            current - videoId
        }
        removed.update { it + (videoId to (it[videoId] ?: 0) + 1) }
        states.update { it - videoId }
        // Noted on disk before the files go, so quitting before they are gone doesn't take the download up again.
        markRemoved(videoId)
        val waitFor = earlier
        val stop = running
        scope.launch(io) {
            waitFor?.join()
            stop?.cancelAndJoin()
            cache.forget(videoId)
        }.invokeOnCompletion { removal.complete() }
    }

    private fun <J : Job> MutableStateFlow<Map<String, J>>.forget(videoId: String, job: J) =
        update { current -> if (current[videoId] === job) current - videoId else current }

    /**
     * Reads what is on disk: finished downloads, and downloads that stopped before they finished (such as when the
     * app was quit), which are listed as failed so they can be retried.
     */
    suspend fun refresh() {
        val removedBefore = removed.value
        val removingBefore = removals.value.keys
        val found = scanDisk()
        val listed = mutableMapOf<String, DownloadState>()
        states.update { current ->
            listed.clear()
            for ((videoId, state) in found) {
                val free = videoId !in current && jobs.value[videoId] == null && videoId !in removingBefore &&
                    removals.value[videoId] == null && removed.value[videoId] == removedBefore[videoId]
                if (free) listed[videoId] = state
            }
            current + listed
        }
        // A removal that ran meanwhile may have found nothing to clear yet; take back what it removed.
        val removedNow = removed.value
        for ((videoId, state) in listed) {
            if (removedNow[videoId] == removedBefore[videoId]) continue
            states.update { current -> if (current[videoId] === state) current - videoId else current }
        }
    }

    /**
     * Reads what is on disk like [refresh], and starts the downloads again that were still wanted when the app quit
     * (running, queued, or waiting for a stream, a network or the server), each where it stopped and in its place in
     * the queue. Ones that failed, were removed, or stopped before Quay noted what is wanted stay as they are.
     */
    suspend fun resumeInterrupted() {
        val dirs = root.children().filter { it.isDirectory() && isSafeFileName(it.name) }
        // What a removal left behind as the app quit goes now.
        for (dir in dirs) {
            val free = jobs.value[dir.name] == null && removals.value[dir.name] == null
            if (free && Path(dir, REMOVED).exists()) cache.forget(dir.name)
        }
        val pending = dirs.filter { Path(it, PENDING).exists() && !Path(it, REMOVED).exists() }.map { it.name }
        refresh()
        for (videoId in pending) {
            if (downloads.value[videoId]?.status == DownloadStatus.FAILED) retry(videoId)
        }
    }

    /** Downloads found on disk, finished or stopped before they finished. */
    private fun scanDisk(): List<Pair<String, DownloadState>> =
        root.children().filter { it.isDirectory() && isSafeFileName(it.name) }.mapNotNull { dir ->
            val label = Path(dir, LABEL).readTextOrNull().orEmpty()
            val order = Path(dir, ORDER).readTextOrNull()?.let(DownloadOrder::decode)
            when {
                // Removed, but the app quit before its files were gone.
                Path(dir, REMOVED).exists() -> null

                Path(dir, COMPLETE).exists() -> dir.name to DownloadState(DownloadStatus.DONE, 1f, label, order = order)

                Path(dir, SOURCE).exists() -> {
                    val saved = savedFiles(dir)
                    val bytes = saved.sumOf { it.sizeOrZero() }
                    val estimate = Path(dir, ESTIMATE).readTextOrNull()?.trim()?.toLongOrNull() ?: 0L
                    dir.name to DownloadState(
                        DownloadStatus.FAILED,
                        savedFraction(dir, saved.size),
                        label,
                        // A download that failed says why; one without a reason stopped as the app quit.
                        error = Path(dir, FAILED).readTextOrNull()?.takeIf { it.isNotBlank() } ?: INTERRUPTED,
                        order = order,
                        bytes = bytes,
                        totalBytes = totalBytes(estimate, bytes),
                    )
                }

                // Queued, or waiting for a network or the server, when the app quit, or failed before it got to the
                // package: nothing of it is saved yet.
                Path(dir, PENDING).exists() || Path(dir, FAILED).exists() -> dir.name to DownloadState(
                    DownloadStatus.FAILED,
                    0f,
                    label,
                    error = Path(dir, FAILED).readTextOrNull()?.takeIf { it.isNotBlank() } ?: INTERRUPTED,
                    order = order,
                )

                // Downloads from before Quay kept init sections and audio tracks cannot play; fetch them again.
                Path(dir, "source.m3u8").exists() -> dir.name to DownloadState(
                    DownloadStatus.FAILED,
                    0f,
                    label,
                    error = "Download again to play offline",
                )

                else -> null
            }
        }

    /** The files of the package saved so far. */
    private fun savedFiles(dir: Path) = dir.children().filter { !it.name.startsWith('.') && !it.name.endsWith(".part") }

    private fun savedFraction(dir: Path, saved: Int): Float {
        val total = Path(dir, TOTAL).readTextOrNull()?.trim()?.toIntOrNull() ?: return 0f
        return (saved.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, MAX_RUNNING_PROGRESS)
    }

    /** The size to show: the estimate, but never less than what is already saved; 0 without an estimate. */
    private fun totalBytes(estimate: Long, saved: Long) = if (estimate > 0L) maxOf(estimate, saved) else 0L

    @Suppress("TooGenericExceptionCaught") // Any failure stops the download and is shown on the Downloads page.
    private suspend fun run(videoId: String, ticket: DownloadTicket) {
        removals.value[videoId]?.join()
        markPending(videoId)
        val error: String? = try {
            gate.inTurn(ticket) { download(videoId) }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            downloadFailureMessage(failure)
        }
        currentCoroutineContext().ensureActive() // removed meanwhile: a late result must not list it again
        // Kept on disk, so the next start lists it as failed rather than taking it up again as interrupted.
        if (error != null) markFailed(videoId, error) else SystemFileSystem.delete(Path(dir(videoId), PENDING), false)
        // Let go of the video before saying it stopped, so a retry the moment it failed starts a new run.
        jobs.forget(videoId, currentCoroutineContext().job)
        set(videoId) {
            if (error == null) {
                it.copy(status = DownloadStatus.DONE, progress = 1f, error = null, bytesPerSecond = 0L)
            } else {
                it.copy(status = DownloadStatus.FAILED, error = error, bytesPerSecond = 0L)
            }
        }
    }

    /**
     * Notes on disk that [videoId] is wanted, with its label and place in the queue, before it waits for its turn,
     * a network or the server: a restart takes it up again whatever it was waiting for ([resumeInterrupted]).
     */
    @Suppress("TooGenericExceptionCaught") // Without the mark it isn't taken up again after a restart; it still runs.
    private suspend fun markPending(videoId: String) {
        val dir = dir(videoId)
        try {
            if (Path(dir, COMPLETE).exists()) return
            // What a removal left behind as the app quit is gone for good; this one starts over.
            if (Path(dir, REMOVED).exists()) cache.forget(videoId)
            // Kept first, so the cache never drops the record written next. From now on what is cached of it stays,
            // and a player that streams it saves all of it.
            cache.keep(videoId)
            val state = states.value[videoId]
            Path(dir, LABEL).writeText(state?.label.orEmpty())
            state?.order?.let { Path(dir, ORDER).writeText(it.encode()) }
            SystemFileSystem.delete(Path(dir, FAILED), mustExist = false)
            Path(dir, PENDING).writeText("")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // See above.
        }
    }

    @Suppress("TooGenericExceptionCaught") // Without the mark it is only listed as interrupted at the next start.
    private fun markFailed(videoId: String, error: String) {
        val dir = dir(videoId)
        if (!dir.exists()) return
        try {
            Path(dir, FAILED).writeText(error)
            SystemFileSystem.delete(Path(dir, PENDING), mustExist = false)
        } catch (_: Exception) {
            // See above.
        }
    }

    /** Notes that [videoId] was removed, before its files go: it is no longer wanted, whatever is left of it. */
    @Suppress("TooGenericExceptionCaught") // Without the mark, quitting before the files are gone resumes it.
    private fun markRemoved(videoId: String) {
        val dir = dir(videoId)
        if (!dir.exists()) return
        try {
            Path(dir, REMOVED).writeText("")
            SystemFileSystem.delete(Path(dir, PENDING), mustExist = false)
        } catch (_: Exception) {
            // See above.
        }
    }

    private fun set(videoId: String, change: (DownloadState) -> DownloadState) {
        states.update { current -> current[videoId]?.let { current + (videoId to change(it)) } ?: current }
    }

    /** Downloads [videoId] in passes; a pass that had to wait for a player starts over, as the player saved files. */
    private suspend fun download(videoId: String) {
        while (!downloadPass(videoId)) Unit
    }

    /**
     * Saves every file of the package that is not on disk yet; false if it paused for a player on the way, after
     * which the next pass reads the package again with a fresh URL and skips what the player saved meanwhile.
     */
    private suspend fun downloadPass(videoId: String): Boolean {
        val dir = dir(videoId)
        if (Path(dir, COMPLETE).exists()) return true
        awaitNetwork(videoId, whileStreaming = { reportSaved(videoId) })
        val stream = retryTransient(::isTransientDownloadFailure, retryDelaysMs) { streamUrl(videoId) }
        val pkg = retryTransient(::isTransientDownloadFailure, retryDelaysMs) { cache.fetchPackage(http, stream.url) }
        currentCoroutineContext().ensureActive()
        // Files from an earlier try, or that a player streamed, stay while the package is the same; a repackaged
        // video starts over.
        if (isOtherPackage(videoId, stream.packageId, pkg)) cache.reset(videoId)
        SystemFileSystem.createDirectories(dir)
        Path(dir, PENDING).writeText("")
        Path(dir, SOURCE).writeText(pkg.signature)
        stream.packageId?.let { cache.setPackage(videoId, it) }
        Path(dir, LABEL).writeText(states.value[videoId]?.label.orEmpty())
        states.value[videoId]?.order?.let { Path(dir, ORDER).writeText(it.encode()) }
        Path(dir, TOTAL).writeText(pkg.files.size.toString())
        Path(dir, ESTIMATE).writeText(pkg.estimatedBytes.toString())
        // The server's playlists, as a player streaming the video reads them too.
        for ((name, text) in pkg.playlists) cache.putText(videoId, name, text)

        val progress = PassProgress(pkg, Clock.System.now().toEpochMilliseconds())
        progress.recount(cache.sizes(videoId))
        report(videoId, progress, now = true)
        try {
            for (file in pkg.files) {
                if (cache.has(videoId, file.name)) continue
                // A player streaming this video saves its files meanwhile, which shows as the download's progress.
                val paused = awaitNetwork(videoId) {
                    progress.recount(cache.sizes(videoId))
                    report(videoId, progress, now = true)
                }
                if (paused) return false
                val size = cache.save(videoId, file.name) { part ->
                    retryTransient(::isTransientDownloadFailure, retryDelaysMs) {
                        http.file(file.url(stream.url), part) { progress.received += it }
                    }
                }
                progress.saved(size)
                currentCoroutineContext().ensureActive()
                report(videoId, progress, now = false)
            }
        } finally {
            // What it got so far shows also when it stops, failed or paused.
            report(videoId, progress, now = true)
        }
        cache.putText(videoId, ENTRY, pkg.entry)
        // What a player streamed of other variants is of no use offline.
        cache.retain(videoId, pkg.files.map { it.name }.toSet() + pkg.playlists.map { it.first } + ENTRY)
        Path(dir, COMPLETE).writeText("ok")
        return true
    }

    /**
     * Shows [progress] at most every [PROGRESS_REPORT_MS], unless [now]: each report reaches the notifications and
     * every screen that shows downloads.
     */
    private fun report(videoId: String, progress: PassProgress, now: Boolean) {
        val at = Clock.System.now().toEpochMilliseconds()
        if (!now && at - progress.reportedAt < PROGRESS_REPORT_MS) return
        progress.reportedAt = at
        val fraction = progress.fraction
        val bytes = progress.savedBytes
        val bytesPerSecond = progress.bytesPerSecond(at)
        set(videoId) {
            it.copy(
                progress = fraction,
                bytesPerSecond = bytesPerSecond,
                bytes = bytes,
                totalBytes = totalBytes(progress.pkg.estimatedBytes, bytes),
            )
        }
    }

    /** Shows how much of [videoId] is on disk before the download read its package, such as what a player saved. */
    private suspend fun reportSaved(videoId: String) {
        val bytes = cache.sizes(videoId).filterKeys { !it.endsWith(".m3u8") }.values.sum()
        set(videoId) { it.copy(bytes = bytes, totalBytes = totalBytes(it.totalBytes, bytes)) }
    }

    /**
     * Whether what is on disk of [videoId] is of another package than [pkg]: another package on record or, with
     * none on record, another package than an earlier try fetched, or, for files a player streamed, playlists that
     * differ. The same package stays the same whatever the server adds to its master playlist, such as a smaller
     * variant.
     */
    private suspend fun isOtherPackage(videoId: String, packageId: String?, pkg: HlsPackage): Boolean {
        val dir = dir(videoId)
        val cached = cache.packageOf(videoId)
        if (packageId != null && cached != null) return cached != packageId
        val source = Path(dir, SOURCE).readTextOrNull()
        if (source != null) return source != pkg.signature
        return pkg.playlists.any { (name, text) -> Path(dir, name).readTextOrNull()?.let { it != text } == true }
    }

    /**
     * Suspends while a player streams or, if the user asked, the network is metered; true if it had to wait.
     * [whileStreaming] runs every few seconds while it waits for a player.
     */
    private suspend fun awaitNetwork(videoId: String, whileStreaming: suspend () -> Unit = {}): Boolean {
        var waited = false
        while (true) {
            when {
                gate.activeStreams.value > 0 -> {
                    set(videoId) { it.copy(status = DownloadStatus.WAITING_FOR_STREAM, bytesPerSecond = 0L) }
                    do {
                        whileStreaming()
                    } while (withTimeoutOrNull(STREAM_PROGRESS_MS) { gate.awaitNoStream() } == null)
                }

                pauseOnMetered.value && isMeteredNow() -> {
                    set(videoId) { it.copy(status = DownloadStatus.WAITING_FOR_UNMETERED, bytesPerSecond = 0L) }
                    awaitMeteredChange()
                }

                else -> {
                    set(videoId) { it.copy(status = DownloadStatus.DOWNLOADING) }
                    return waited
                }
            }
            waited = true
        }
    }

    /**
     * Waits until the network or the setting may let a download paused for a metered network go on: with
     * [meteredUpdates], until either changes, which needs no timer that wakes the device; otherwise a few seconds.
     */
    private suspend fun awaitMeteredChange() {
        val updates = meteredUpdates ?: return delay(meteredRecheckMs)
        // Looks again after a long while too, in case a change was never reported.
        withTimeoutOrNull(METERED_FALLBACK_MS) {
            combine(pauseOnMetered, updates) { pause, metered -> pause && metered }.first { !it }
        }
    }

    /**
     * [isMetered] at most every few seconds (on macOS it starts a process); with [meteredUpdates], metered only while
     * both say so, so an unmetered network a report missed still lets the download go on.
     */
    private fun isMeteredNow(): Boolean {
        meteredUpdates?.let { return it.value && isMetered() }
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - meteredCheckedAt >= meteredRecheckMs) {
            metered = isMetered()
            meteredCheckedAt = now
        }
        return metered
    }

    internal companion object {
        /** The playlist a finished download plays from. */
        const val ENTRY = "quay.m3u8"
        const val COMPLETE = ".complete"
        const val SOURCE = ".source"
        const val LABEL = ".label"
        const val TOTAL = ".total"
        const val ESTIMATE = ".estimate"
        const val ORDER = ".order"

        /** Holds why a download failed; an unfinished download without it stopped as the app quit. */
        const val FAILED = ".failed"

        /** Marks a download that is wanted (queued, waiting or running), which a restart takes up again. */
        const val PENDING = ".pending"

        /** Marks a download the user removed, whose files are on their way out. */
        const val REMOVED = ".removed"

        /** What notes that a download is wanted, and as what: kept when its package files are replaced. */
        val RECORD = setOf(PENDING, LABEL, ORDER)

        /** Every file that tells of a download, rather than holding the video. */
        val MARKERS = RECORD + setOf(COMPLETE, SOURCE, TOTAL, ESTIMATE, FAILED, REMOVED)

        /**
         * Whether the folder [dir] holds a download the user wants, finished, running, waiting or failed: the cache
         * keeps it. One the user removed is not wanted, whatever is left of it.
         */
        fun isWanted(dir: Path): Boolean = !Path(dir, REMOVED).exists() &&
            listOf(PENDING, COMPLETE, SOURCE, FAILED).any { Path(dir, it).exists() }

        /** What a download the app quit in the middle of says on the Downloads page until it carries on. */
        const val INTERRUPTED = "Stopped before it finished"
        const val METERED_RECHECK_MS = 5_000L

        /** How long a download waiting for an unmetered network trusts [meteredUpdates] before it asks again. */
        const val METERED_FALLBACK_MS = 15 * 60_000L

        /** How often a running download shows its progress at most. */
        const val PROGRESS_REPORT_MS = 1_000L

        /** How often the progress of a download shows what a player streaming its video saved. */
        const val STREAM_PROGRESS_MS = 2_000L
        const val MAX_RUNNING_PROGRESS = 0.99f
    }
}

/**
 * What one pass of a download has of [pkg] on disk: counted once, then kept up as each file is saved. A film has
 * thousands of files, and counting them all again after each one cost more CPU than receiving them.
 */
private class PassProgress(val pkg: HlsPackage, private val startedAt: Long) {
    var savedFiles = 0
        private set
    var savedBytes = 0L
        private set

    /** Bytes received in this pass, for its speed. */
    var received = 0L

    /** When it was last shown. */
    var reportedAt = Long.MIN_VALUE

    val fraction: Float
        get() = (savedFiles.toFloat() / pkg.files.size.coerceAtLeast(1)).coerceAtMost(
            HlsDownloads.MAX_RUNNING_PROGRESS,
        )

    fun bytesPerSecond(now: Long) = received * MILLIS_PER_SECOND / (now - startedAt).coerceAtLeast(1L)

    /** Counts what of the package is in [sizes], the files on disk, such as after a player saved some. */
    fun recount(sizes: Map<String, Long>) {
        savedFiles = 0
        savedBytes = 0L
        for (file in pkg.files) {
            val size = sizes[file.name] ?: continue
            savedFiles++
            savedBytes += size
        }
    }

    fun saved(size: Long) {
        savedFiles++
        savedBytes += size
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}

/** One file of a package to download: its name in the package's flat folder, and where it comes from. */
internal class HlsFile(val name: String, private val playlistRef: String?) {
    fun url(masterUrl: String): String {
        val playlistUrl = playlistRef?.let { resolveUrl(masterUrl, it) } ?: masterUrl
        return resolveUrl(playlistUrl, name)
    }
}

/**
 * Everything one video's offline copy needs: [files] to download in order, the server's [playlists], which a player
 * streaming the video reads as well, and [entry], the master playlist of what the download keeps, written last.
 * Every file keeps the name it has in the server's flat package folder, the same a player streams it by, so a
 * download and a stream of the video share their files. [signature] tells whether an earlier, unfinished try
 * fetched the same package. [estimatedBytes] is about how much it all weighs, from the variant's bit rate and
 * duration; 0 if unknown.
 */
internal class HlsPackage(
    val files: List<HlsFile>,
    val playlists: List<Pair<String, String>>,
    val entry: String,
    val signature: String,
    val estimatedBytes: Long = 0L,
) {
    companion object {
        /** Reads the package at [masterUrl], with its [surround] sound beside the stereo version. */
        suspend fun fetch(http: HlsHttp, masterUrl: String, surround: Boolean = false): HlsPackage {
            val masterText = http.text(masterAddress(masterUrl, surround))
            val masterName = masterUrl.substringBefore('#').substringBefore('?').substringAfterLast('/')
            check(isSafeFileName(masterName) && masterName != HlsDownloads.ENTRY) { UNSUPPORTED }
            if (!Hls.isMaster(masterText)) {
                val media = Hls.parseMedia(masterText)
                check(media.ended) { STILL_PACKAGED }
                val files = media.fileNames().map { HlsFile(it, null) }
                return HlsPackage(files, listOf(masterName to masterText), masterText, masterText)
            }
            val master = Hls.parseMaster(masterText)
            val variant = offlineVariant(master)
            val playlistRefs = offlinePlaylists(master)
            check(playlistRefs.all(::isSafeFileName)) { UNSUPPORTED }
            val files = mutableListOf<HlsFile>()
            val names = HashSet<String>()
            val playlists = mutableListOf(masterName to masterText)
            val texts = StringBuilder(masterText)
            var estimatedBytes = 0L
            for (ref in playlistRefs) {
                val text = http.text(resolveUrl(masterUrl, ref))
                texts.append('\n').append(text)
                val media = Hls.parseMedia(text)
                // A package still being made lists only part of the video; only a finished one is kept offline.
                check(media.ended) { STILL_PACKAGED }
                if (ref == variant.uri) estimatedBytes = estimateBytes(variant, media)
                for (name in media.fileNames()) if (names.add(name)) files += HlsFile(name, ref)
                playlists += ref to text
            }
            return HlsPackage(files, playlists, offlineEntry(masterText), texts.toString(), estimatedBytes)
        }

        /** The init sections and segments of a playlist, which all sit in the package's flat folder. */
        private fun HlsMediaPlaylist.fileNames(): List<String> {
            val names = initUris + segments.map { it.uri }
            check(names.all(::isSafeFileName)) { UNSUPPORTED }
            return names
        }

        /** The variant a download keeps: the best one. */
        private fun offlineVariant(master: HlsMaster): HlsVariant =
            master.variants.maxByOrNull { it.bandwidth } ?: error("The master playlist has no variant")

        /**
         * The media playlists a download keeps: the best variant, and every audio track and subtitle it plays with,
         * stereo and surround.
         */
        private fun offlinePlaylists(master: HlsMaster): List<String> {
            val variant = offlineVariant(master)
            val audioGroups = master.variants.filter { it.uri == variant.uri }.map { it.audioGroup }
            val renditions = master.renditions.filter { rendition ->
                when (rendition.type) {
                    "AUDIO" -> null in audioGroups || rendition.groupId in audioGroups
                    "SUBTITLES" -> variant.subtitlesGroup == null || rendition.groupId == variant.subtitlesGroup
                    else -> false
                }
            }
            return (listOf(variant.uri) + renditions.map { it.uri }).distinct()
        }

        /**
         * [masterText] with only what a download keeps: the master playlist a downloaded video plays from, offline or
         * while a player streams it, so the player asks for no other variant.
         */
        fun offlineEntry(masterText: String): String {
            if (!Hls.isMaster(masterText)) return masterText
            val kept = offlinePlaylists(Hls.parseMaster(masterText)).toSet()
            return Hls.rewrite(masterText) { it.takeIf { ref -> ref in kept } }
        }

        /**
         * The variant's average bit rate (its peak if the playlist has no average) over its duration. The bit rate
         * of a variant with an audio group includes one audio track; other tracks are small next to the video.
         */
        fun estimateBytes(variant: HlsVariant, media: HlsMediaPlaylist): Long {
            val bitsPerSecond = variant.averageBandwidth ?: variant.bandwidth
            val seconds = media.segments.lastOrNull()?.endSeconds ?: 0.0
            return (bitsPerSecond * seconds / BITS_PER_BYTE).toLong().coerceAtLeast(0L)
        }

        private const val BITS_PER_BYTE = 8

        /** Why a package still being made (a playlist without `#EXT-X-ENDLIST`) is not downloaded. */
        const val STILL_PACKAGED = "This video is still being packaged"

        /** Why a package whose files are not all in one flat folder, as Quay's server makes them, is not kept. */
        const val UNSUPPORTED = "This video can't be kept offline"
    }
}
