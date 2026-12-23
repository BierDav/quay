package quay.data.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HlsDownloadsTest {
    private val server = FakeHlsServer()
    private val root = FakeHlsServer.tempDir()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun cache(
        scope: CoroutineScope = this.scope,
        maxBytes: Long = DEFAULT_STREAM_CACHE_BYTES,
        surround: Boolean = false,
    ) = StreamCache(
        root,
        scope,
        Dispatchers.IO,
        MutableStateFlow(maxBytes),
        HlsHttp(server.client),
        retryDelaysMs = emptyList(),
        surround = { surround },
    )

    private fun downloads(
        gate: DownloadGate = DownloadGate(),
        scope: CoroutineScope = this.scope,
        metered: Boolean = false,
        cache: StreamCache = cache(scope),
    ) = HlsDownloads(
        cache = cache,
        scope = scope,
        io = Dispatchers.IO,
        streamUrl = { StreamUrl(server.masterUrl(), PACKAGE) },
        pauseOnMetered = MutableStateFlow(metered),
        isMetered = { metered },
        gate = gate,
        http = HlsHttp(server.client),
        retryDelaysMs = emptyList(),
        meteredRecheckMs = 10L,
    )

    private suspend fun HlsDownloads.awaitStatus(videoId: String, status: DownloadStatus): DownloadState =
        withTimeout(10_000) { downloads.first { it[videoId]?.status == status } }.getValue(videoId)

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        // Joined, so nothing the test started still writes into the folder while it is deleted.
        scope.coroutineContext.job.cancelAndJoin()
        root.deleteRecursively()
    }

    @Test
    fun downloadsEveryFileThePlayerNeedsOffline() = runBlocking<Unit> {
        val engine = downloads()
        engine.enqueue("v1", "Show S1E1")
        engine.awaitStatus("v1", DownloadStatus.DONE)

        val entry = assertNotNull(engine.localPlaylist("v1"))
        val dir = Path(root, "v1")
        // Every URI of every local playlist, starting at the entry, is a file in the folder.
        val pending = ArrayDeque(listOf(entry.name))
        val seen = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (!seen.add(name)) continue
            val file = Path(dir, name)
            assertTrue(file.exists(), "$name is missing")
            if (name.endsWith(".m3u8")) {
                val text = file.readTextOrNull()!!
                val uris = text.lines().map(String::trim).flatMap { line ->
                    when {
                        line.isEmpty() -> emptyList()
                        line.startsWith("#") -> listOfNotNull(Hls.attribute(line, "URI"))
                        else -> listOf(line)
                    }
                }
                assertTrue(uris.none { it.contains('/') }, "$name points outside the folder: $uris")
                pending += uris
            }
        }
        val expected = setOf("init-main.mp4", "init-audio-0.mp4", "init-audio-1.mp4", "subtitles-0.vtt") +
            FakeHlsServer.RENDITIONS.flatMap { r -> (0 until 4).map { server.segmentName(r, it) } }
        assertTrue(seen.containsAll(expected), "missing ${expected - seen}")
        assertEquals("Show S1E1", engine.downloads.value.getValue("v1").label)
    }

    @Test
    fun refusesAPackageStillBeingMade() = runBlocking<Unit> {
        server.publish(2, ended = false)
        val engine = downloads()
        engine.enqueue("v1")
        val failed = engine.awaitStatus("v1", DownloadStatus.FAILED)
        assertEquals(HlsPackage.STILL_PACKAGED, failed.error)
        assertNull(engine.localPlaylist("v1"))
        assertEquals(
            0,
            server.requestsOf(server.segmentName("main", 0)),
            "a segment of the unfinished package was fetched",
        )
    }

    @Test
    fun failureKeepsWhatItGotAndRetryContinuesThere() = runBlocking<Unit> {
        val engine = downloads()
        val broken = server.segmentName("audio-1", 2)
        server.failing[broken] = 404
        engine.enqueue("v1")
        val failed = engine.awaitStatus("v1", DownloadStatus.FAILED)
        assertEquals("This video is no longer on the server", failed.error)
        assertTrue(failed.progress > 0f)
        assertNull(engine.localPlaylist("v1"))

        server.failing.clear()
        val before = server.requestsOf(server.segmentName("main", 0))
        engine.retry("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertEquals(before, server.requestsOf(server.segmentName("main", 0)), "a saved segment was fetched again")
        assertEquals(2, server.requestsOf(broken))
    }

    @Test
    fun retryingTheMomentItFailsStartsAgain() = runBlocking<Unit> {
        val engine = downloads()
        server.failing[server.segmentName("main", 0)] = 404
        // Unconfined: retries on the thread that reports the failure, before the failed run has returned.
        launch(Dispatchers.Unconfined) {
            engine.downloads.first { it["v1"]?.status == DownloadStatus.FAILED }
            server.failing.clear()
            engine.retry("v1")
        }
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertNotNull(engine.localPlaylist("v1"))
    }

    @Test
    fun waitsWhileAPlayerStreamsAndContinuesWithAFreshUrl() = runBlocking<Unit> {
        val gate = DownloadGate()
        val hold = gate.holdForStream()
        val engine = downloads(gate)
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.WAITING_FOR_STREAM)
        server.token = "token-2"
        hold.release()
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertNotNull(engine.localPlaylist("v1"))
    }

    @Test
    fun removeStopsAndDeletesTheDownload() = runBlocking<Unit> {
        val engine = downloads()
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        engine.remove("v1")
        withTimeout(10_000) { while (Path(root, "v1").exists()) kotlinx.coroutines.delay(10) }
        assertFalse("v1" in engine.downloads.value)
        withTimeout(10_000) { engine.running.first { !it } }
    }

    @Test
    fun reportsWhatItSavedAndAboutHowBigItGets() = runBlocking<Unit> {
        val engine = downloads()
        engine.enqueue("v1", "Show S1E1", DownloadOrder("show", 1, 1))
        val running = withTimeout(10_000) {
            engine.downloads.first { it["v1"]?.run { bytes > 0L || done } == true }
        }.getValue("v1")
        assertEquals(DownloadOrder("show", 1, 1), running.order)
        engine.awaitStatus("v1", DownloadStatus.DONE)
        val estimate = Path(root, "v1", HlsDownloads.ESTIMATE).readTextOrNull()?.toLongOrNull()
        assertTrue((estimate ?: 0L) > 0L, "no estimate from the master playlist's bit rate")
        // The fake server's files are far smaller than its bit rate says, so the estimate stands.
        assertEquals(estimate, engine.downloads.value.getValue("v1").totalBytes)
    }

    @Test
    fun retryKeepsTheOrderOnDiskAndOtherwiseTakesTheOneGiven() = runBlocking<Unit> {
        for (name in listOf("old", "kept")) {
            SystemFileSystem.createDirectories(Path(root, name))
            Path(root, name, HlsDownloads.SOURCE).writeText("x")
        }
        Path(root, "kept", HlsDownloads.ORDER).writeText(DownloadOrder("show", 1, 1).encode())
        val engine = downloads()
        engine.refresh()

        engine.retry("old", DownloadOrder("show", 1, 2))
        engine.retry("kept", DownloadOrder("other"))

        assertEquals(DownloadOrder("show", 1, 2), engine.downloads.value.getValue("old").order)
        assertEquals(DownloadOrder("show", 1, 1), engine.downloads.value.getValue("kept").order)
        engine.awaitStatus("old", DownloadStatus.DONE)
        engine.awaitStatus("kept", DownloadStatus.DONE)
    }

    @Test
    fun enqueueingRightAfterRemovingDownloadsAgain() = runBlocking<Unit> {
        val engine = downloads()
        engine.enqueue("v1")
        engine.remove("v1")
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertNotNull(engine.localPlaylist("v1"), "the removal deleted the new download")
    }

    @Test
    fun refreshRightAfterRemovingDoesNotListItAgain() = runBlocking<Unit> {
        val engine = downloads()
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        engine.remove("v1")
        engine.refresh()
        assertFalse("v1" in engine.downloads.value, "a removed download came back")
        // Let the removal finish before the test deletes the folder too.
        withTimeout(10_000) { while (Path(root, "v1").exists()) kotlinx.coroutines.delay(10) }
    }

    @Test
    fun refreshListsFinishedInterruptedAndOldDownloads() = runBlocking<Unit> {
        val engine = downloads()
        engine.enqueue("done")
        engine.awaitStatus("done", DownloadStatus.DONE)
        SystemFileSystem.createDirectories(Path(root, "stopped"))
        Path(root, "stopped", HlsDownloads.SOURCE).writeText("x")
        Path(root, "stopped", HlsDownloads.TOTAL).writeText("4")
        Path(root, "stopped", "init-main.mp4").writeText("x")
        Path(root, "stopped", HlsDownloads.ESTIMATE).writeText("100")
        Path(root, "stopped", HlsDownloads.ORDER).writeText(DownloadOrder("show", 2, 3).encode())
        SystemFileSystem.createDirectories(Path(root, "legacy"))
        Path(root, "legacy", "source.m3u8").writeText("#EXTM3U")

        val fresh = downloads()
        fresh.refresh()
        val states = fresh.downloads.value
        assertEquals(DownloadStatus.DONE, states.getValue("done").status)
        assertEquals(DownloadStatus.FAILED, states.getValue("stopped").status)
        assertEquals(0.25f, states.getValue("stopped").progress)
        assertEquals(1L, states.getValue("stopped").bytes)
        assertEquals(100L, states.getValue("stopped").totalBytes)
        // A retry after a restart keeps its place among the show's episodes.
        assertEquals(DownloadOrder("show", 2, 3), states.getValue("stopped").order)
        assertEquals("Download again to play offline", states.getValue("legacy").error)
    }

    @Test
    fun aDownloadTheAppQuitInTheMiddleOfCarriesOnAtTheNextStart() = runBlocking<Unit> {
        // Half of it got saved before the app quit: a run killed mid-way leaves no reason why it stopped.
        val broken = server.segmentName("main", 2)
        server.failing[broken] = 404
        val first = downloads()
        first.enqueue("v1", "Show S1E1", DownloadOrder("show", 1, 1))
        first.awaitStatus("v1", DownloadStatus.FAILED)
        // As a run killed mid-way leaves it: still wanted, with no reason why it stopped.
        SystemFileSystem.delete(Path(root, "v1", HlsDownloads.FAILED))
        Path(root, "v1", HlsDownloads.PENDING).writeText("")
        server.failing.clear()
        val saved = server.requestsOf(server.segmentName("main", 0))

        val next = downloads()
        next.resumeInterrupted()
        next.awaitStatus("v1", DownloadStatus.DONE)
        assertNotNull(next.localPlaylist("v1"))
        assertEquals(saved, server.requestsOf(server.segmentName("main", 0)), "a saved segment was fetched again")
        assertEquals("Show S1E1", next.downloads.value.getValue("v1").label)
        assertEquals(DownloadOrder("show", 1, 1), next.downloads.value.getValue("v1").order)
    }

    @Test
    fun aDownloadThatFailedStaysFailedAtTheNextStart() = runBlocking<Unit> {
        server.failing[server.segmentName("main", 1)] = 404
        val first = downloads()
        first.enqueue("v1")
        first.awaitStatus("v1", DownloadStatus.FAILED)
        server.failing.clear()

        val next = downloads()
        next.resumeInterrupted()
        val state = next.downloads.value.getValue("v1")
        assertEquals(DownloadStatus.FAILED, state.status)
        assertEquals("This video is no longer on the server", state.error)
        assertFalse(next.running.value, "a failed download started again by itself")

        // Retried by hand, it is no longer failed, so quitting in the middle of it would carry on.
        next.retry("v1")
        next.awaitStatus("v1", DownloadStatus.DONE)
        assertFalse(Path(root, "v1", HlsDownloads.FAILED).exists())
    }

    @Test
    fun aDownloadThatFailedBeforeItsPackageStaysListedAtTheNextStart() = runBlocking<Unit> {
        server.failing["master.m3u8"] = 404
        val first = downloads()
        first.enqueue("v1", "Show S1E4", DownloadOrder("show", 1, 4))
        first.awaitStatus("v1", DownloadStatus.FAILED)
        assertFalse(Path(root, "v1", HlsDownloads.SOURCE).exists())

        val next = downloads()
        next.resumeInterrupted()
        val state = next.downloads.value.getValue("v1")
        assertEquals(DownloadStatus.FAILED, state.status)
        assertEquals("This video is no longer on the server", state.error)
        assertEquals("Show S1E4", state.label)
        assertFalse(next.running.value, "a failed download started again by itself")
    }

    @Test
    fun replacingThePackageKeepsTheRecordThatItIsWanted() = runBlocking<Unit> {
        val dir = Path(root, "v1")
        SystemFileSystem.createDirectories(Path(dir, "audio"))
        Path(dir, HlsDownloads.PENDING).writeText("")
        Path(dir, HlsDownloads.LABEL).writeText("Show S1E1")
        Path(dir, HlsDownloads.ORDER).writeText(DownloadOrder("show", 1, 1).encode())
        Path(dir, HlsDownloads.SOURCE).writeText("old")
        Path(dir, HlsDownloads.TOTAL).writeText("3")
        Path(dir, HlsDownloads.FAILED).writeText("No connection to the server")
        Path(dir, "seg0.m4s").writeText("x")
        Path(dir, "audio", "seg0.m4s").writeText("x")

        cache().reset("v1")

        // A failed download has no PENDING: its reason keeps it listed, and kept.
        assertEquals(
            setOf(HlsDownloads.PENDING, HlsDownloads.LABEL, HlsDownloads.ORDER, HlsDownloads.FAILED),
            SystemFileSystem.list(dir).map { it.name }.toSet(),
        )
    }

    @Test
    fun resumingTakesUpDownloadsAlreadyListedAsInterrupted() = runBlocking<Unit> {
        SystemFileSystem.createDirectories(Path(root, "v1"))
        Path(root, "v1", HlsDownloads.SOURCE).writeText("x")
        Path(root, "v1", HlsDownloads.PENDING).writeText("")
        val engine = downloads()
        // The Downloads page read the disk before the profile was open.
        engine.refresh()
        assertEquals(HlsDownloads.INTERRUPTED, engine.downloads.value.getValue("v1").error)

        engine.resumeInterrupted()
        engine.awaitStatus("v1", DownloadStatus.DONE)
    }

    @Test
    fun aDownloadWaitingForAnUnmeteredNetworkGoesOnWhenTheNetworkChangesWithoutAskingAgain() = runBlocking<Unit> {
        val metered = MutableStateFlow(true)
        var asked = 0
        val engine = HlsDownloads(
            cache = cache(),
            scope = scope,
            io = Dispatchers.IO,
            streamUrl = { StreamUrl(server.masterUrl(), PACKAGE) },
            pauseOnMetered = MutableStateFlow(true),
            isMetered = { asked++ > -1 },
            http = HlsHttp(server.client),
            retryDelaysMs = emptyList(),
            meteredRecheckMs = 10L,
            meteredUpdates = metered,
        )
        engine.enqueue("v1", "Show S1E1")
        engine.awaitStatus("v1", DownloadStatus.WAITING_FOR_UNMETERED)
        // Waiting needs neither the CPU kept awake nor a look at the network every few milliseconds.
        assertFalse(engine.transferring.value, "a download waiting for Wi-Fi counts as fetching")
        kotlinx.coroutines.delay(100)
        assertEquals(1, asked, "the network was polled although its changes are reported")
        assertEquals(0, server.requestsOf("master.m3u8"))

        metered.value = false
        engine.awaitStatus("v1", DownloadStatus.DONE)
        // Derived from the states, it follows them a moment later.
        withTimeout(10_000) { engine.transferring.first { !it } }
        assertNotNull(engine.localPlaylist("v1"))
    }

    @Test
    fun turningOffPauseOnMeteredLetsAWaitingDownloadGoOnAtOnce() = runBlocking<Unit> {
        val pause = MutableStateFlow(true)
        val engine = HlsDownloads(
            cache = cache(),
            scope = scope,
            io = Dispatchers.IO,
            streamUrl = { StreamUrl(server.masterUrl(), PACKAGE) },
            pauseOnMetered = pause,
            isMetered = { true },
            http = HlsHttp(server.client),
            retryDelaysMs = emptyList(),
            meteredUpdates = MutableStateFlow(true),
        )
        engine.enqueue("v1", "Show S1E1")
        engine.awaitStatus("v1", DownloadStatus.WAITING_FOR_UNMETERED)
        pause.value = false
        engine.awaitStatus("v1", DownloadStatus.DONE)
    }

    @Test
    fun aQueuedDownloadComesBackAfterARestartWithItsLabelAndPlace() = runBlocking<Unit> {
        // Waiting for an unmetered network, nothing of it is saved yet when the app quits.
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = downloads(scope = running, metered = true)
        first.enqueue("v1", "Show S1E2", DownloadOrder("show", 1, 2))
        first.awaitStatus("v1", DownloadStatus.WAITING_FOR_UNMETERED)
        running.coroutineContext.job.cancelAndJoin()

        val next = downloads()
        next.resumeInterrupted()
        next.awaitStatus("v1", DownloadStatus.DONE)
        assertEquals("Show S1E2", next.downloads.value.getValue("v1").label)
        assertEquals(DownloadOrder("show", 1, 2), next.downloads.value.getValue("v1").order)
    }

    @Test
    fun aDownloadStoppedBeforeQuayNotedWhatIsWantedIsNotTakenUp() = runBlocking<Unit> {
        // Partly saved by an earlier version, which noted no failure either: it may have failed for good.
        SystemFileSystem.createDirectories(Path(root, "v1"))
        Path(root, "v1", HlsDownloads.SOURCE).writeText("x")
        val engine = downloads()
        engine.resumeInterrupted()
        assertEquals(DownloadStatus.FAILED, engine.downloads.value.getValue("v1").status)
        assertFalse(engine.running.value, "a download nobody asked for again started by itself")
    }

    @Test
    fun aRemovedDownloadStaysRemovedIfTheAppQuitsBeforeItsFilesAreGone() = runBlocking<Unit> {
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = downloads(scope = running, metered = true)
        first.enqueue("v1", "Show S1E1")
        first.awaitStatus("v1", DownloadStatus.WAITING_FOR_UNMETERED)
        assertTrue(Path(root, "v1", HlsDownloads.PENDING).exists())
        first.remove("v1")
        // Noted at once, before the files go in the background.
        assertFalse(Path(root, "v1", HlsDownloads.PENDING).exists())
        running.coroutineContext.job.cancelAndJoin()

        // As if the app quit before the folder was deleted.
        SystemFileSystem.createDirectories(Path(root, "v2"))
        Path(root, "v2", HlsDownloads.SOURCE).writeText("x")
        Path(root, "v2", HlsDownloads.PENDING).writeText("")
        Path(root, "v2", HlsDownloads.REMOVED).writeText("")
        val next = downloads()
        next.resumeInterrupted()
        assertNull(next.downloads.value["v1"])
        assertNull(next.downloads.value["v2"])
        assertFalse(next.running.value)
        assertFalse(Path(root, "v2").exists(), "what the removal left behind stays on disk")
    }

    /** Opens [videoId] through [cache] the way a player does, reading the playlists of the video and first audio. */
    private suspend fun play(cache: StreamCache, videoId: String): StreamSession {
        val session = cache.open(videoId, server.masterUrl(), PACKAGE) { StreamUrl(server.masterUrl(), PACKAGE) }
        assertTrue(session.awaitReady())
        session.file(session.entryName)
        session.file("main.m3u8")
        session.file("audio-0.m3u8")
        return session
    }

    @Test
    fun aDownloadSkipsWhatAPlayerStreamedOfTheVideo() = runBlocking<Unit> {
        val cache = cache()
        val session = play(cache, "v1")
        val streamed = listOf("init-main.mp4", server.segmentName("main", 0), server.segmentName("main", 1))
        streamed.forEach { session.file(it) }
        session.close()

        val engine = downloads(cache = cache)
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        for (name in streamed) assertEquals(1, server.requestsOf(name), "$name was fetched again")
        assertNotNull(engine.localPlaylist("v1"))
    }

    @Test
    fun aPlayerPlaysWhatAPartialDownloadSavedAndFetchesTheRest() = runBlocking<Unit> {
        val cache = cache()
        val missing = server.segmentName("main", 2)
        server.failing[missing] = 503
        val engine = downloads(cache = cache)
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.FAILED)
        server.failing.clear()
        val saved = server.segmentName("main", 1)
        assertEquals(1, server.requestsOf(saved))

        val session = play(cache, "v1")
        // The player gets what the download keeps, and plays the segments the download saved from disk.
        assertEquals(Path(root, "v1", HlsDownloads.ENTRY), session.file(session.entryName))
        assertEquals(Path(root, "v1", saved), session.file(saved))
        assertEquals(1, server.requestsOf(saved), "a downloaded segment was fetched again")
        assertTrue(session.file(missing).exists())
        session.close()
    }

    @Test
    fun watchingAVideoThatIsDownloadingSavesAllOfItWhateverTheCacheSize() = runBlocking<Unit> {
        // Room for two segments: a cache this small would drop what it fetched ahead long before the end.
        val cache = cache(maxBytes = 250L)
        val gate = DownloadGate()
        val hold = gate.holdForStream()
        val engine = downloads(gate, cache = cache)
        engine.enqueue("v1", "Show S1E1")
        engine.awaitStatus("v1", DownloadStatus.WAITING_FOR_STREAM)

        val session = play(cache, "v1")
        session.position(0.0)
        val segments = (0 until 4).map { server.segmentName("main", it) }
        withTimeout(10_000) {
            while (!segments.all { Path(root, "v1", it).exists() }) kotlinx.coroutines.delay(20)
        }
        // The download shows what the player saved for it.
        withTimeout(10_000) { engine.downloads.first { (it["v1"]?.bytes ?: 0L) >= 400L } }
        assertEquals(0L, cache.usedBytes.value, "a kept video took room of the cache")
        session.close()
        hold.release()

        engine.awaitStatus("v1", DownloadStatus.DONE)
        for (name in segments) assertEquals(1, server.requestsOf(name), "$name was fetched twice")
        assertNotNull(engine.localPlaylist("v1"))
    }

    @Test
    fun removingADownloadWhileItPlaysLeavesNoRecordOfIt() = runBlocking<Unit> {
        // Room for about two segments once it is no longer kept.
        val cache = cache(maxBytes = 2_500L)
        val engine = downloads(cache = cache)
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        val session = play(cache, "v1")
        engine.remove("v1")
        // The removal notes itself at once and goes last of the records, once the job stopped.
        withTimeout(10_000) { while (Path(root, "v1", HlsDownloads.REMOVED).exists()) kotlinx.coroutines.delay(10) }
        assertNull(engine.localPlaylist("v1"), "the removed download still plays offline")
        // What it has now counts toward the cache, which shrinks to its size, and fetching ahead stays within it.
        session.position(0.0)
        kotlinx.coroutines.delay(500)
        assertTrue(cache.usedBytes.value <= 2_500L, "used ${cache.usedBytes.value} of 2500 after the removal")

        // Downloaded again while it plays, it stays after a restart.
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        session.close()
        val next = downloads()
        next.resumeInterrupted()
        assertNotNull(next.localPlaylist("v1"), "the download came back removed")
    }

    @Test
    fun aFinishedDownloadKeepsOnlyWhatItPlaysOffline() = runBlocking<Unit> {
        val cache = cache()
        play(cache, "v1").close()
        // Something a player streamed that the download has no use for, such as another variant's playlist.
        cache.putText("v1", "other.m3u8", "#EXTM3U\n")
        val engine = downloads(cache = cache)
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertFalse(Path(root, "v1", "other.m3u8").exists())
        assertTrue(Path(root, "v1", server.segmentName("main", 0)).exists())
    }

    @Test
    fun keepsSurroundSoundBesideStereoWhereTheDevicePlaysIt() = runBlocking<Unit> {
        server.addSurround()
        val engine = downloads(cache = cache(surround = true))
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        val entry = assertNotNull(engine.localPlaylist("v1")).readTextOrNull()
        assertEquals(FakeHlsServer.SURROUND_MASTER, entry)
        for (rendition in FakeHlsServer.RENDITIONS + "eac3-0") {
            assertTrue(Path(root, "v1", server.segmentName(rendition, 3)).exists(), rendition)
        }
    }

    @Test
    fun leavesSurroundSoundOutWhereTheDeviceCannotPlayIt() = runBlocking<Unit> {
        server.addSurround()
        val engine = downloads()
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertEquals(FakeHlsServer.MASTER, assertNotNull(engine.localPlaylist("v1")).readTextOrNull())
        assertEquals(0, server.requestsOf("eac3-0.m3u8"))
    }

    @Test
    fun aMasterPlaylistTheServerRewroteKeepsWhatTheDownloadSaved() = runBlocking<Unit> {
        val broken = server.segmentName("main", 2)
        server.failing[broken] = 404
        val engine = downloads()
        engine.enqueue("v1")
        engine.awaitStatus("v1", DownloadStatus.FAILED)
        server.failing.clear()
        // Same package, and the server added a smaller variant to its master playlist.
        val fallback = """
            #EXT-X-STREAM-INF:BANDWIDTH=500000,AUDIO="audio"
            fallback.m3u8
        """.trimIndent()
        server.files["master.m3u8"] = (FakeHlsServer.MASTER + fallback).encodeToByteArray()
        val saved = server.segmentName("main", 0)
        engine.retry("v1")
        engine.awaitStatus("v1", DownloadStatus.DONE)
        assertEquals(1, server.requestsOf(saved), "the download started over")
    }

    private companion object {
        const val PACKAGE = "package-1"
    }
}
