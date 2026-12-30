package quay.data.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import quay.data.model.Resolution
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamCacheTest {
    // 40 six-second segments of 1 KB per rendition: four minutes of video.
    private val server = FakeHlsServer(segments = 40, segmentBytes = 1_000)
    private val root = FakeHlsServer.tempDir()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val maxBytes = MutableStateFlow(DEFAULT_STREAM_CACHE_BYTES)

    private fun cache() =
        StreamCache(root, scope, Dispatchers.IO, maxBytes, HlsHttp(server.client), retryDelaysMs = emptyList())

    private fun cached(videoId: String, rendition: String) = (0 until 40).filter {
        Path(root, videoId, server.segmentName(rendition, it)).exists()
    }

    private suspend fun eventually(what: String, check: () -> Boolean) {
        withTimeout(10_000) {
            while (!check()) delay(20)
        }
        assertTrue(check(), what)
    }

    /** Opens [videoId] the way a player does: the master playlist, then the video and default audio playlists. */
    private suspend fun play(cache: StreamCache, videoId: String, packageId: String? = null): StreamSession {
        val session = cache.open(videoId, server.masterUrl(), packageId) { StreamUrl(server.masterUrl(), packageId) }
        assertTrue(session.awaitReady())
        session.file(session.entryName)
        session.file("main.m3u8")
        session.file("audio-0.m3u8")
        return session
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        // Joined, so nothing the test started still writes into the folder while it is deleted.
        scope.coroutineContext.job.cancelAndJoin()
        root.deleteRecursively()
    }

    @Test
    fun fetchesAheadToTheEndOfTheRenditionsThePlayerUses() = runBlocking<Unit> {
        val cache = cache()
        val session = play(cache, "v1")
        session.position(0.0)
        eventually("the whole video and audio track are cached") {
            cached("v1", "main").size == 40 && cached("v1", "audio-0").size == 40
        }
        assertEquals(emptyList(), cached("v1", "audio-1"), "an audio track the player did not pick was fetched")
        val before = server.requestsOf(server.segmentName("main", 10))
        assertEquals(Path(root, "v1", server.segmentName("main", 10)), session.file(server.segmentName("main", 10)))
        assertEquals(before, server.requestsOf(server.segmentName("main", 10)), "a cached segment was fetched again")
    }

    @Test
    fun fetchesOnlyTheSoundAheadWhileThePictureIsOff() = runBlocking<Unit> {
        val cache = cache()
        val session = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        // As with the screen off: the player plays the sound alone.
        session.fetchVideo(false)
        assertTrue(session.awaitReady())
        listOf(session.entryName, "main.m3u8", "audio-0.m3u8").forEach { session.file(it) }
        session.position(0.0)
        eventually("the whole audio track is cached") { cached("v1", "audio-0").size == 40 }
        assertEquals(emptyList(), cached("v1", "main"), "video was fetched ahead while only the sound plays")

        // The screen comes on again: the video follows.
        session.fetchVideo(true)
        eventually("the video is cached") { cached("v1", "main").size == 40 }
    }

    private fun addSmallPicture() {
        for ((name, file) in server.files.filterKeys { "main" in it }) {
            val copy = if (name.endsWith(".m3u8")) file.decodeToString().replace("main", "fallback") else null
            server.files[name.replace("main", "fallback")] = copy?.encodeToByteArray() ?: file
        }
        server.files["master.m3u8"] = (
            FakeHlsServer.MASTER.replace("BANDWIDTH=2000000", "BANDWIDTH=2000000,RESOLUTION=1920x804") +
                """#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=1280x536,AUDIO="group_audio"""" + "\nfallback.m3u8\n"
            ).encodeToByteArray()
    }

    @Test
    fun freesTheWorkersFetchingLargeSegmentsWhenThePlayerDropsToHD() = runBlocking<Unit> {
        addSmallPicture()
        val gate = CompletableDeferred<Unit>()
        val large = (0 until 4).map { server.segmentName("main", it) }
        large.forEach { server.stalled[it] = gate }
        try {
            val session = cache().open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
            session.fetchResolution(Resolution.FULL_HD)
            session.file("main.m3u8")
            session.file("fallback.m3u8")
            eventually("every worker is busy on the large picture") { large.all { server.requestsOf(it) > 0 } }
            session.fetchResolution(Resolution.HD)
            eventually("the small picture loads before any large request completes") {
                cached("v1", "fallback").size == 40
            }
            assertEquals(emptyList(), cached("v1", "main"))
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun fetchesOnlyTheResolutionThePlayerIsHeldToAhead() = runBlocking<Unit> {
        addSmallPicture()
        val session = cache().open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        session.fetchResolution(Resolution.HD)
        assertTrue(session.awaitReady())
        // The player opened in the other resolution and then switched, so it asked for both playlists.
        listOf(session.entryName, "main.m3u8", "fallback.m3u8", "audio-0.m3u8").forEach { session.file(it) }
        session.position(0.0)
        eventually("the whole small picture is cached") { cached("v1", "fallback").size == 40 }
        assertEquals(emptyList(), cached("v1", "main"), "the other resolution was fetched ahead too")
        assertEquals(listOf(0.0..240.0), session.cachedSeconds())

        session.fetchResolution(null)
        eventually("both are cached for a player that picks") { cached("v1", "main").size == 40 }
    }

    @Test
    fun reportsWhereThePictureAndTheSoundAreBothOnDisk() = runBlocking<Unit> {
        val cache = cache()
        val session = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        assertTrue(session.awaitReady())
        assertEquals(emptyList(), session.cachedSeconds(), "something was on disk before the player asked for it")
        // Opened two minutes in, so fetching ahead starts there and never reaches back to the start.
        session.position(120.0)
        listOf(session.entryName, "main.m3u8", "audio-0.m3u8").forEach { session.file(it) }
        eventually("the rest of the video is cached") {
            cached("v1", "main").size == 20 && cached("v1", "audio-0").size == 20
        }
        assertEquals(listOf(120.0..240.0), session.cachedSeconds())

        // A seek back to the start reads the first segment of the picture: without its sound, it is not on hand.
        session.file(server.segmentName("main", 0))
        assertEquals(listOf(120.0..240.0), session.cachedSeconds())
        session.file(server.segmentName("audio-0", 0))
        assertEquals(listOf(0.0..6.0, 120.0..240.0), session.cachedSeconds())

        // With only the sound playing, the picture does not count.
        session.fetchVideo(false)
        session.file(server.segmentName("audio-0", 1))
        assertEquals(listOf(0.0..12.0, 120.0..240.0), session.cachedSeconds())

        // Opened again, as after a failure: what is on disk shows before the player asks for any playlist.
        session.close()
        val again = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        assertTrue(again.awaitReady())
        assertEquals(listOf(0.0..6.0, 120.0..240.0), again.cachedSeconds())
    }

    @Test
    fun fetchesAVideoWithItsSoundInsideAheadWhileThePictureIsOff() = runBlocking<Unit> {
        // One or no audio track: the server puts the sound in the video's own playlist.
        val muxed = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000
            main.m3u8
        """.trimIndent()
        server.files["master.m3u8"] = muxed.encodeToByteArray()
        val cache = cache()
        val session = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        session.fetchVideo(false)
        assertTrue(session.awaitReady())
        listOf(session.entryName, "main.m3u8").forEach { session.file(it) }
        session.position(0.0)
        eventually("the video and its sound are cached") { cached("v1", "main").size == 40 }
    }

    @Test
    fun reportsNetworkBytesOnceWhenAPlayerReadsTheSameSliceTwice() = runBlocking<Unit> {
        val name = server.segmentName("main", 0)
        val samples = mutableListOf<Pair<String, Int>>()
        val cache = StreamCache(
            root = root,
            scope = scope,
            io = Dispatchers.IO,
            maxBytes = maxBytes,
            http = HlsHttp(server.client),
            onMediaTransfer = { url ->
                object : StreamTransfer {
                    private var received = 0

                    override fun onBytes(bytes: Int) {
                        received += bytes
                    }

                    override fun onEnd() {
                        samples.add(url.substringAfterLast('/') to received)
                    }
                }
            },
        )
        val url = server.masterUrl()
        val session = cache.open("v1", url) { StreamUrl(url) }
        assertTrue(session.awaitReady())
        session.file("init-main.mp4")
        session.file(name)
        session.file(name)

        assertEquals(listOf(name to 1_000), samples)
        assertEquals(1, server.requestsOf(name))
    }

    @Test
    fun aSlowSegmentDoesNotHoldBackTheOnesAfterIt() = runBlocking<Unit> {
        val slow = server.segmentName("main", 1)
        val gate = CompletableDeferred<Unit>()
        server.stalled[slow] = gate
        try {
            val cache = cache()
            val session = play(cache, "v1")
            session.position(0.0)
            eventually("the segments after the slow one are cached while it still loads") {
                (2 until 6).all { Path(root, "v1", server.segmentName("main", it)).exists() }
            }
            assertFalse(Path(root, "v1", slow).exists(), "the slow segment finished before its gate opened")
            gate.complete(Unit)
            eventually("the slow segment is cached once it arrives") { Path(root, "v1", slow).exists() }
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun keepsAMinuteBehindThePlayheadWithinItsSize() = runBlocking<Unit> {
        // Room for about 33 segment pairs besides the playlists.
        maxBytes.value = 72_000
        val cache = cache()
        val session = play(cache, "v1")
        session.position(0.0)
        eventually("it filled the cache ahead") { cached("v1", "main").size >= 30 }
        delay(300)
        assertTrue(cache.usedBytes.value <= maxBytes.value, "used ${cache.usedBytes.value} of ${maxBytes.value}")
        assertEquals(0, cached("v1", "main").first())

        session.position(120.0)
        eventually("it moved on to the end") { 39 in cached("v1", "main") && 39 in cached("v1", "audio-0") }
        val kept = cached("v1", "main")
        // It dropped the start to fit the rest, but kept the minute behind 120 s: segment 10 starts at 60 s.
        assertTrue(kept.first() > 0, "nothing behind the playhead was dropped: $kept")
        assertTrue((10..39).all { it in kept }, "kept $kept")
        assertTrue(cache.usedBytes.value <= maxBytes.value)
    }

    @Test
    fun itsSizeWinsOverTheMinuteBehind() = runBlocking<Unit> {
        // Room for the playlists and about 30 seconds: less than the minute it would keep behind.
        maxBytes.value = 16_000
        val cache = cache()
        val session = play(cache, "v1")
        session.position(0.0)
        delay(500)
        for (i in 10..20) session.file(server.segmentName("main", i))
        session.position(126.0)
        delay(12_000) // past the grace for what the player just read
        eventually("it shrank back to its size") { cache.usedBytes.value <= maxBytes.value }
    }

    @Test
    fun reopeningAVideoKeepsServingIt() = runBlocking<Unit> {
        val cache = cache()
        play(cache, "v1")
        val again = play(cache, "v1")
        assertEquals(Path(root, "v1", server.segmentName("main", 2)), again.file(server.segmentName("main", 2)))
        assertTrue(Path(root, "v1", server.segmentName("main", 2)).exists())
    }

    @Test
    fun reopeningAClosedVideoKeepsServingIt() = runBlocking<Unit> {
        val cache = cache()
        play(cache, "v1").close()
        val again = play(cache, "v1")
        assertEquals(Path(root, "v1", server.segmentName("main", 2)), again.file(server.segmentName("main", 2)))
        assertTrue(Path(root, "v1", server.segmentName("main", 2)).exists())
    }

    @Test
    fun dropsVideosNoLongerPlayingFirst() = runBlocking<Unit> {
        val cache = cache()
        val first = play(cache, "old")
        first.position(0.0)
        eventually("the first video is cached") { cached("old", "main").size == 40 }
        first.close()

        maxBytes.value = 72_000
        val second = play(cache, "new")
        second.position(0.0)
        eventually("the new video filled the cache") { cached("new", "main").size >= 30 }
        assertFalse(Path(root, "old").exists(), "the old video is still cached")
        assertTrue(cache.usedBytes.value <= maxBytes.value)
    }

    @Test
    fun neverDropsAVideoKeptForOfflinePlayback() = runBlocking<Unit> {
        val cache = cache()
        cache.keep("kept")
        val first = play(cache, "kept")
        first.position(0.0)
        eventually("the kept video is saved") { cached("kept", "main").size == 40 }
        first.close()
        assertEquals(0L, cache.usedBytes.value, "the kept video takes room of the cache")

        maxBytes.value = 72_000
        val second = play(cache, "new")
        second.position(0.0)
        eventually("the new video filled the cache") { cached("new", "main").size >= 30 }
        assertEquals(40, cached("kept", "main").size, "the cache dropped part of a kept video")
        assertTrue(cache.usedBytes.value <= maxBytes.value)

        // Removed from the downloads, it is gone.
        cache.forget("kept")
        assertFalse(Path(root, "kept").exists())
    }

    @Test
    fun refreshesAnExpiredStreamUrl() = runBlocking<Unit> {
        val cache = cache()
        val session = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        assertTrue(session.awaitReady())
        server.token = "token-2"
        session.file(server.segmentName("main", 5))
        assertTrue(Path(root, "v1", server.segmentName("main", 5)).exists())
    }

    @Test
    fun aChangedPackageStartsOver() = runBlocking<Unit> {
        val cache = cache()
        val session = play(cache, "v1")
        session.file(server.segmentName("main", 3))
        session.close()
        // The second cache has its own lock, so wait until the first session has stopped writing.
        withTimeout(10_000) { session.stopped.join() }
        Path(root, "v1", "main.m3u8").writeText("#EXTM3U\n# an older package\n")

        val again = cache().open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        assertTrue(again.awaitReady())
        assertFalse(Path(root, "v1", server.segmentName("main", 3)).exists(), "a segment of the old package stayed")
    }

    @Test
    fun followsAPackageStillBeingMade() = runBlocking<Unit> {
        val growing = FakeHlsServer(segments = 40, segmentBytes = 1_000, published = 4)
        val cache = StreamCache(
            root,
            scope,
            Dispatchers.IO,
            maxBytes,
            HlsHttp(growing.client),
            retryDelaysMs = emptyList(),
            liveReloadMs = 50,
        )
        val session = cache.open("v1", growing.masterUrl(), packageId = "a1") { StreamUrl(growing.masterUrl()) }
        assertTrue(session.awaitReady())
        assertTrue(session.live)
        session.file(session.entryName)
        session.file("main.m3u8")
        session.file("audio-0.m3u8")
        session.position(0.0)
        fun cachedMain() = (0 until 40).filter { Path(root, "v1", growing.segmentName("main", it)).exists() }
        eventually("what exists is cached") { cachedMain().size == 4 }
        delay(300)
        assertEquals(
            0,
            growing.requestsOf(growing.segmentName("main", 4)),
            "a segment that does not exist was asked for",
        )

        growing.publish(10, ended = false)
        eventually("new segments are fetched ahead") { cachedMain().size == 10 }
        assertTrue(Path(root, "v1", "main.m3u8").readTextOrNull().orEmpty().contains(growing.segmentName("main", 9)))
        // What the player reads of the playlist is what exists now.
        growing.publish(12, ended = false)
        val playlist = session.file("main.m3u8").readTextOrNull().orEmpty()
        assertTrue(playlist.contains(growing.segmentName("main", 11)), "the player got a stale playlist")

        growing.publish(40, ended = true)
        eventually("the finished package is cached") { cachedMain().size == 40 && !session.live }
        assertTrue(Path(root, "v1", "master.m3u8").readTextOrNull().orEmpty().contains("subtitles-0.m3u8"))
        session.close()

        // Opened again once ready, what was cached while it was made stays.
        val before = growing.requestsOf(growing.segmentName("main", 3))
        val again = cache.open("v1", growing.masterUrl(), packageId = "a1") { StreamUrl(growing.masterUrl()) }
        assertTrue(again.awaitReady())
        assertFalse(again.live)
        again.file(growing.segmentName("main", 3))
        assertEquals(before, growing.requestsOf(growing.segmentName("main", 3)), "the package was cached anew")
        again.close()

        // Another package (a new packaging attempt) uses the same names; nothing cached of the old one is served.
        val other = cache.open("v1", growing.masterUrl(), packageId = "a2") { StreamUrl(growing.masterUrl()) }
        assertTrue(other.awaitReady())
        other.file(growing.segmentName("main", 3))
        val after = growing.requestsOf(growing.segmentName("main", 3))
        assertTrue(after > before, "a segment of the old package was served")
        other.close()
    }

    @Test
    fun failsOnceTheServerPlaysAnotherPackage() = runBlocking<Unit> {
        val growing = FakeHlsServer(segments = 40, segmentBytes = 1_000, published = 4)
        val cache = StreamCache(
            root,
            scope,
            Dispatchers.IO,
            maxBytes,
            HlsHttp(growing.client),
            retryDelaysMs = emptyList(),
            liveReloadMs = 60_000,
        )
        var playing = "a1"
        val session = cache.open("v1", growing.masterUrl(), packageId = "a1") {
            StreamUrl(growing.masterUrl(), playing)
        }
        assertTrue(session.awaitReady())
        session.file("main.m3u8")

        // A new URL of the same package carries on.
        growing.token = "token-2"
        growing.publish(6, ended = false)
        val playlist = session.file("main.m3u8").readTextOrNull().orEmpty()
        assertTrue(playlist.contains(growing.segmentName("main", 5)), "the refreshed URL was not used")

        // Once the server plays another package, its files are never mixed in: the session fails.
        growing.token = "token-3"
        playing = "a2"
        assertFailsWith<StreamPackageChangedException> { session.file("main.m3u8") }
        assertFailsWith<StreamPackageChangedException> { session.file(growing.segmentName("main", 39)) }
        session.close()
    }

    @Test
    fun anotherPackageWhileItOpensIsAFailureToTryAgainNotTheOldUrlToPlayDirectly() = runBlocking<Unit> {
        val growing = FakeHlsServer(segments = 40, segmentBytes = 1_000, published = 4)
        val cache = StreamCache(
            root,
            scope,
            Dispatchers.IO,
            maxBytes,
            HlsHttp(growing.client),
            retryDelaysMs = emptyList(),
            liveReloadMs = 60_000,
        )
        // The URL the player got expired before the cache read the package, and the server plays another one now.
        val stale = growing.masterUrl()
        growing.token = "token-2"
        val session = cache.open("v1", stale, packageId = "a1") { StreamUrl(growing.masterUrl(), "a2") }
        assertFailsWith<StreamPackageChangedException>("the player learns to ask for the new package") {
            session.awaitReady()
        }
        assertEquals(0, growing.requestsOf(growing.segmentName("main", 0)), "the old package was fetched ahead")
        session.close()
    }

    @Test
    fun adaptiveStreamsCanUseTheRefreshedUrlDirectly() = runBlocking<Unit> {
        val cache = cache()
        val single = cache.open("single", server.masterUrl(), cacheAdaptiveStreams = false) {
            StreamUrl(server.masterUrl())
        }
        assertTrue(single.awaitReady())
        single.close()
        val previousPlaylistReads = server.requestsOf("main.m3u8")

        server.files["master.m3u8"] = (
            FakeHlsServer.MASTER.replace("BANDWIDTH=2000000", "BANDWIDTH=2000000,RESOLUTION=1920x804") +
                "#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=1280x536\nfallback.m3u8\n"
            ).encodeToByteArray()
        val stale = server.masterUrl()
        server.token = "token-2"
        val fresh = server.masterUrl()
        val adaptive = cache.open("adaptive", stale, "package", cacheAdaptiveStreams = false) {
            StreamUrl(fresh, "package")
        }
        assertEquals(fresh, adaptive.directUrl())
        assertEquals(600_000L, adaptive.directFallbackBandwidth)
        assertFalse(adaptive.directSurround)
        assertEquals(setOf(Resolution.FULL_HD, Resolution.HD), adaptive.directResolutions)
        assertEquals(previousPlaylistReads, server.requestsOf("main.m3u8"))
        assertEquals(0, server.requestsOf("fallback.m3u8"))
        adaptive.close()
    }

    @Test
    fun surroundSoundIsListedToThePlayerAndOnlyWhatItPlaysIsFetchedAhead() = runBlocking<Unit> {
        server.addSurround()
        play(cache(), "v1", "package").let { stereo ->
            stereo.position(0.0)
            eventually("the video is cached") { cached("v1", "main").size == 40 }
            assertEquals(FakeHlsServer.MASTER, stereo.file(stereo.entryName).readTextOrNull())
            stereo.close()
        }
        val before = server.requestsOf(server.segmentName("main", 5))
        val cache = StreamCache(
            root,
            scope,
            Dispatchers.IO,
            maxBytes,
            HlsHttp(server.client),
            retryDelaysMs = emptyList(),
            surround = { true },
        )
        // One rendition of the picture, so the cache serves it even to a player that picks between them itself.
        val session = cache.open("v1", server.masterUrl(), "package", cacheAdaptiveStreams = false) {
            StreamUrl(server.masterUrl(), "package")
        }
        assertTrue(session.awaitReady())
        assertEquals(FakeHlsServer.SURROUND_MASTER, session.file(session.entryName).readTextOrNull())
        session.file("main.m3u8")
        session.file("eac3-0.m3u8")
        session.position(0.0)
        eventually("the surround track is cached") { cached("v1", "eac3-0").size == 40 }
        assertEquals(emptyList(), cached("v1", "audio-1"), "a track the player did not pick was fetched")
        assertEquals(before, server.requestsOf(server.segmentName("main", 5)), "what was cached was fetched again")
        session.close()

        // The connection turned out too slow for it.
        val slow = cache.open("v1", server.masterUrl(), "package", surround = false) {
            StreamUrl(server.masterUrl(), "package")
        }
        assertTrue(slow.awaitReady())
        assertEquals(FakeHlsServer.MASTER, slow.file(slow.entryName).readTextOrNull())
        assertEquals(40, cached("v1", "eac3-0").size, "what was cached is kept")
    }

    @Test
    fun aServerThatIsDownWhileItOpensIsAFailureToTryAgainNotAPackageToPlayDirectly() = runBlocking<Unit> {
        val cache = cache()
        server.failing["master.m3u8"] = 503
        val down = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        val failure = runCatching { down.awaitReady() }.exceptionOrNull()
        assertEquals(503, (failure as? DownloadHttpException)?.status, "the player learns it may pass")
        down.close()

        // Back up: the player's next try opens a new session, which caches as usual.
        server.failing.remove("master.m3u8")
        val session = play(cache, "v1")
        session.position(0.0)
        eventually("the video is cached once the server is back") { cached("v1", "main").size == 40 }

        // A package the cache cannot read still plays directly.
        server.failing["master.m3u8"] = 404
        assertFalse(cache.open("v2", server.masterUrl()) { StreamUrl(server.masterUrl()) }.awaitReady())
    }

    @Test
    fun fetchingAheadNeverGivesUpOnASegmentThatFails() = runBlocking<Unit> {
        val cache = cache()
        val broken = server.segmentName("main", 2)
        // Reading the playlists starts prefetching, so the first request must already fail.
        server.failing[broken] = 503
        play(cache, "v1")
        eventually("it fetched past the failing segment") { cached("v1", "main").size == 39 }
        assertTrue(server.requestsOf(broken) >= 1)
        assertFalse(Path(root, "v1", broken).exists())
        server.failing.remove(broken)
        eventually("it fetched the segment once the server served it again") { cached("v1", "main").size == 40 }
    }

    @Test
    fun matchesOnlyTheStreamItWasOpenedFor() {
        val cache = cache()
        val session = cache.open("v1", server.masterUrl()) { StreamUrl(server.masterUrl()) }
        assertEquals(
            "segment-main-000001.m4s",
            session.nameOf("https://quay.test/stream/token-1/segment-main-000001.m4s"),
        )
        assertEquals(null, session.nameOf("https://quay.test/stream/token-9/segment-main-000001.m4s"))
        assertEquals(null, session.nameOf("https://quay.test/stream/token-1/../secret"))
        assertEquals(session, cache.sessionFor("https://quay.test/stream/token-1/main.m3u8"))
        session.close()
        assertEquals(null, cache.sessionFor("https://quay.test/stream/token-1/main.m3u8"))
    }
}
