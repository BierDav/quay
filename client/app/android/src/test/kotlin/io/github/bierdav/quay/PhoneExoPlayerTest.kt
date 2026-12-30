package io.github.bierdav.quay

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.metadata.MetadataRenderer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.test.utils.FakeAudioRenderer
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.FakeVideoRenderer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import quay.data.download.DownloadHttpException
import quay.data.download.StreamCache
import quay.data.download.StreamUrl
import quay.data.model.Resolution
import quay.ui.player.PlayerTrackKind
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ExoPlayer as the phone and TV app build it ([phoneExoPlayer]: [LivePackageMediaSourceFactory] reading through
 * [StreamCacheDataSource]), on the JVM under
 * Robolectric with Media3's fake clock and renderers, against a local server. No emulator or device: the renderers
 * take the samples without decoding them.
 *
 * The fixture in `src/test/resources/hls` is two one-second H.264 segments at 64×36, made with
 * `ffmpeg -f lavfi -i testsrc=size=64x36:rate=10 -t 2 -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 10 -an
 * -f hls -hls_time 1 -hls_list_size 0 -hls_playlist_type vod -hls_segment_filename 'segment%d.ts' index.m3u8`.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
// A plain Application, so Robolectric doesn't start QuayApplication's sync, database and Koin.
@Config(sdk = [ROBOLECTRIC_SDK], application = Application::class)
class PhoneExoPlayerTest {
    private val server = FixtureServer()
    private val root = Files.createTempDirectory("quay-stream-cache").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var player: ExoPlayer? = null

    @After
    fun tearDown() {
        player?.release()
        scope.cancel()
        server.stop()
        root.deleteRecursively()
    }

    @Test
    fun `plays an HLS stream through the stream cache to the end`() {
        val cache = cache()
        val url = server.url("index.m3u8")
        val session = cache.open(VIDEO_ID, url) { StreamUrl(url) }
        assertTrue(runBlocking { session.awaitReady() }, "the cache read the package")

        val player = play(cache, url)
        TestPlayerRunHelper.advance(player).untilState(Player.STATE_ENDED)

        assertNull(player.playerError)
        for (segment in listOf("segment0.ts", "segment1.ts")) {
            assertTrue(File(root, "$VIDEO_ID/$segment").isFile, "$segment is on disk")
            assertEquals(1, server.requests(segment), "$segment came from the server once, for the cache")
        }
    }

    @Test
    fun `a segment that answers 404 through the stream cache ends in a playback error`() {
        server.missing += "segment1.ts"
        val cache = cache()
        val url = server.url("index.m3u8")
        val session = cache.open(VIDEO_ID, url) { StreamUrl(url) }
        assertTrue(runBlocking { session.awaitReady() })

        val player = play(cache, url)
        val error = TestPlayerRunHelper.advance(player).untilPlayerError()

        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertEquals(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, error.errorCode, error.errorCodeName)
        val cause = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<DownloadHttpException>().first()
        assertEquals(HTTP_NOT_FOUND, cause.status)
        assertEquals(1, server.requests("segment0.ts"), "the first segment still played")
    }

    @Test
    fun `without a cache session a 404 segment reports the bad HTTP status`() {
        server.missing += "segment1.ts"
        val player = play(cache(), server.url("index.m3u8"))
        val error = TestPlayerRunHelper.advance(player).untilPlayerError()

        assertEquals(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, error.errorCode, error.errorCodeName)
        val cause = generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().first()
        assertEquals(HTTP_NOT_FOUND, cause.responseCode)
        assertEquals(1, server.requests("segment0.ts"), "the player fetched the first segment itself")
        assertEquals(0, root.walk().count { it.name.endsWith(".ts") }, "nothing went through the cache")
    }

    @Test
    fun `a package still being made waits on a playlist that stops growing, then plays to its end`() {
        // An EVENT playlist that has only its first segment so far, as while the upload behind it still runs.
        server.files["live.m3u8"] = livePlaylist(segments = 1, ended = false).encodeToByteArray()
        val clock = FakeClock(true)
        val item = MediaItem.Builder()
            .setUri(server.url("live.m3u8"))
            .setLiveConfiguration(LivePackagePlayer.LIVE_CONFIGURATION)
            .build()
        val player = play(cache(), item, clock)
        do {
            val timeline = TestPlayerRunHelper.advance(player).untilTimelineChanges()
        } while (timeline.getWindow(0, Timeline.Window()).isPlaceholder)
        // Media3 has read the first playlist; it has not changed since.
        val start = clock.elapsedRealtime()

        // Stock HLS gives a playlist up as stuck when it reloads it unchanged three and a half target durations (3.5 s
        // here) after it last changed. Media3 asks for the next reload only once it has processed the last one, so a
        // second request past UNCHANGED_MS means it processed an unchanged reload well past that.
        val lateReloads = AtomicInteger()
        server.onRequest = { name ->
            if (name == "live.m3u8" && clock.elapsedRealtime() - start >= UNCHANGED_MS) lateReloads.incrementAndGet()
        }
        TestPlayerRunHelper.advance(player).untilBackgroundThreadCondition { lateReloads.get() >= 2 }
        assertNull(player.playerError, "the unchanged playlist did not stop playback")
        assertEquals(Player.STATE_BUFFERING, player.playbackState, "it waits for more")

        server.files["live.m3u8"] = livePlaylist(segments = 2, ended = true).encodeToByteArray()
        TestPlayerRunHelper.advance(player).untilState(Player.STATE_ENDED)
        assertNull(player.playerError)
        assertEquals(1, server.requests("segment1.ts"), "the segment that arrived later played")
    }

    @Test
    fun `a position past what exists of a growing package lands within it, and its duration is the whole video's`() {
        server.files["live.m3u8"] = livePlaylist(segments = 2, ended = false).encodeToByteArray()
        val item = MediaItem.Builder()
            .setUri(server.url("live.m3u8"))
            .setLiveConfiguration(LivePackagePlayer.LIVE_CONFIGURATION)
            .build()
        val exo = play(cache(), item)
        val live = LivePackagePlayer(exo).apply { fullDurationMs = FULL_DURATION_MS }
        // Until the player read the playlist, it knows nothing of what exists.
        assertNull(live.availableMs)
        assertNull(live.restorePositionMs(RESTORED_MS))
        assertEquals(RESTORED_MS, live.withinAvailable(RESTORED_MS))
        do {
            val timeline = TestPlayerRunHelper.advance(exo).untilTimelineChanges()
        } while (timeline.getWindow(0, Timeline.Window()).isPlaceholder)

        val available = checkNotNull(live.availableMs) { "what exists of the growing package" }
        assertTrue(available in 1..FIXTURE_MS, "available $available")
        assertEquals(FULL_DURATION_MS, live.duration, "the seek bar spans the whole video")
        val within = (available - LivePackagePlayer.LIVE_EDGE_MS).coerceAtLeast(0)
        assertEquals(within, live.withinAvailable(RESTORED_MS))
        assertEquals(within, live.restorePositionMs(RESTORED_MS))

        // Where a retry resumes, past what exists so far, goes through the clamp rather than waiting there.
        live.seekTo(RESTORED_MS)
        assertTrue(exo.currentPosition <= available, "it stands at ${exo.currentPosition}, past $available")
        assertNull(exo.playerError)

        // Once the package is whole, it is a plain video again and seeks pass through.
        server.files["live.m3u8"] = livePlaylist(segments = 2, ended = true).encodeToByteArray()
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
        assertNull(live.availableMs)
        assertEquals(RESTORED_MS, live.withinAvailable(RESTORED_MS))
    }

    @Test
    fun `a package that finishes before the first timeline clamps a restored position to its final duration`() {
        server.files["live.m3u8"] = livePlaylist(segments = 2, ended = true).encodeToByteArray()
        val item = MediaItem.Builder()
            .setUri(server.url("live.m3u8"))
            .setLiveConfiguration(LivePackagePlayer.LIVE_CONFIGURATION)
            .build()
        val exo = play(cache(), item)
        val live = LivePackagePlayer(exo).apply { fullDurationMs = FULL_DURATION_MS }
        assertNull(live.restorePositionMs(RESTORED_MS))
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_READY)

        assertNull(live.availableMs)
        assertEquals(FIXTURE_MS, live.restorePositionMs(RESTORED_MS))
        assertEquals(1_000L, live.restorePositionMs(1_000L))

        live.seekTo(checkNotNull(live.restorePositionMs(RESTORED_MS)))
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
        assertNull(exo.playerError)
    }

    @Test
    fun `without the picture only the sound of a package with its own audio track loads`() {
        for (name in AUDIO_FIXTURE) {
            server.files[name] = checkNotNull(javaClass.getResourceAsStream("/hls-audio/$name")).use { it.readBytes() }
        }
        val url = server.url("master.m3u8")
        val video = listOf("main-0.m4s", "main-1.m4s")

        playToEnd(url) { it }
        assertTrue(video.all { server.requests(it) == 1 }, "the picture played")

        // The ID3 track an HLS package carries with its video stays unselected with the video off, as
        // DefaultTrackSelector picks a metadata track only with its primary track group: a custom track selector or a
        // Media3 upgrade must keep it so, or the video loads for that track.
        playToEnd(url, ::withoutPicture)
        assertTrue(video.all { server.requests(it) == 1 }, "a video segment loaded without the picture")
        assertTrue(server.requests("audio-1.m4s") == 2, "the sound played")
    }

    @Test
    fun `a film plays its surround sound, and the menu lists each language once`() {
        val exo = openSurround()

        val formats = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.map { group ->
            (0 until group.length).map { group.getTrackFormat(it).sampleMimeType }
        }
        val atmos = listOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_E_AC3_JOC)
        assertEquals(listOf(atmos, listOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AC3)), formats)
        val menu = exo.audioMenu()
        assertEquals(listOf("en", "de"), menu.map { it.language })

        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
        assertNull(exo.playerError)
        assertEquals(1, server.requests(ATMOS_SEGMENT), "the Atmos track played")
        assertEquals(0, server.requests("segment-audio-0-000000.m4s"), "its stereo version stayed on the server")
        assertEquals(0, server.requests(AC3_SEGMENT), "the other language did too")

        // The other language, chosen by hand, has surround sound as well.
        playAgain(exo) { it.setOverrideForType(menu[1].key as TrackSelectionOverride) }
        assertEquals(1, server.requests(AC3_SEGMENT))
        assertEquals(listOf(false, true), exo.audioMenu().map { it.selected })
    }

    @Test
    fun `over a slow connection every language plays in stereo`() {
        val exo = openSurround(::inStereo)
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
        assertNull(exo.playerError)
        assertEquals(1, server.requests("segment-audio-0-000000.m4s"))

        // A language chosen while there was surround sound.
        val german = exo.currentTracks.groups.last { it.type == C.TRACK_TYPE_AUDIO }.mediaTrackGroup
        val chosen = exo.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(german, 1))
        exo.trackSelectionParameters = inStereo(chosen.build())
        playAgain(exo) { it }
        assertEquals(1, server.requests("segment-audio-1-000000.m4s"))

        assertEquals(0, server.requests(ATMOS_SEGMENT) + server.requests(AC3_SEGMENT), "no surround sound loaded")
        assertEquals(listOf("en", "de"), exo.audioMenu().map { it.language })
    }

    @Test
    fun `a device without Dolby decoders plays stereo`() {
        val exo = openSurround(dolby = false)
        val menu = exo.audioMenu()
        assertEquals(listOf("en", "de"), menu.map { it.language })
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
        playAgain(exo) { it.setOverrideForType(menu[1].key as TrackSelectionOverride) }

        assertNull(exo.playerError)
        assertEquals(1, server.requests("segment-audio-0-000000.m4s"))
        assertEquals(1, server.requests("segment-audio-1-000000.m4s"))
        assertEquals(0, server.requests(ATMOS_SEGMENT) + server.requests(AC3_SEGMENT), "no surround sound loaded")
    }

    @Test
    fun `a film is held to the chosen resolution with the chosen sound, also in a stream opened again`() {
        val exo = openSurround(twoResolutions = true)
        val selection = PhoneTrackSelection(exo) {}
        // The full picture states no codecs, for which ExoPlayer alone would leave it out.
        assertEquals(listOf(Resolution.FULL_HD, Resolution.HD), exo.currentTracks.pictures().keys.sortedDescending())
        selection.selectTrack(exo.audioMenu()[1])

        selection.selectResolution(Resolution.FULL_HD, exo.currentTracks)
        playAgain(exo) { it }
        val small = server.requests("segment-fallback-000000.m4s")
        assertEquals(1, server.requests("segment-main-000000.m4s"), "it plays in Full HD")
        assertEquals("1920x804", exo.shownPicture())

        selection.selectResolution(Resolution.HD, exo.currentTracks)
        playAgain(exo) { it }
        assertEquals("1280x536", exo.shownPicture())
        assertEquals(small + 1, server.requests("segment-fallback-000000.m4s"))
        assertEquals(1, server.requests("segment-main-000000.m4s"), "nothing more in Full HD")
        assertEquals(listOf(false, true), exo.audioMenu().map { it.selected }, "the sound stays")

        // Opened again, the playlist describes the same picture in other words.
        server.files["master.m3u8"] = TWO_RESOLUTIONS.replace("BANDWIDTH=1500000", "BANDWIDTH=1600000")
            .encodeToByteArray()
        selection.selectResolution(Resolution.FULL_HD, exo.currentTracks)
        exo.setMediaItem(MediaItem.fromUri(server.url("master.m3u8")))
        exo.prepare()
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_READY)
        selection.follow(exo.currentTracks)
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
        assertEquals("1920x804", exo.shownPicture())

        selection.selectResolution(null, exo.currentTracks)
        assertTrue(exo.trackSelectionParameters.overrides.values.none { it.type == C.TRACK_TYPE_VIDEO })
        assertNull(exo.playerError)
    }

    private val fastConnection = object : BandwidthMeter by BandwidthMeter.NO_OP {
        override fun getBitrateEstimate() = 40_000_000L
    }

    @Test
    fun `a newly enabled track can start slowly and recovery counts seconds at playback speed`() {
        val time = FakeClock(false)
        val video = StreamVideo(time)
        fun picture(width: Int, height: Int, rate: Int) = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(width).setHeight(height).setAverageBitrate(rate).build()

        val group = TrackGroup(picture(1920, 1080, 12_000_000), picture(1280, 720, 2_000_000))
        val choice = checkNotNull(
            video.createTrackSelections(
                arrayOf(ExoTrackSelection.Definition(group, 0, 1)),
                fastConnection,
                MediaSource.MediaPeriodId("video"),
                Timeline.EMPTY,
            ).single(),
        )
        fun pick(bufferUs: Long): Resolution? {
            choice.updateSelectedTrack(0, bufferUs, C.TIME_UNSET, emptyList(), Array(2) { MediaChunkIterator.EMPTY })
            return video.prefetch
        }

        choice.enable()
        choice.onRebuffer()
        assertEquals(Resolution.FULL_HD, pick(0), "the new track is still starting")
        time.advanceTime(5_000)
        choice.onRebuffer()
        assertEquals(Resolution.HD, pick(0))
        time.advanceTime(20_000)
        choice.onPlaybackSpeed(2f)
        assertEquals(Resolution.HD, pick(25_000_000))
        assertEquals(Resolution.FULL_HD, pick(40_000_000))
    }

    @Test
    fun `Auto recovers from a stalled segment without throwing away the refilled buffer`() {
        // Independent seconds with their own timestamps. Stall the big picture, then stop the small one
        // once it has enough buffered to switch up, so the test controls when the hold ends.
        server.files["master.m3u8"] = buildString {
            appendLine("#EXTM3U")
            val variants = listOf(Triple("big", "1920x1080", 15_000_000), Triple("small", "1280x720", 2_000_000))
            for ((name, size, rate) in variants) {
                appendLine("#EXT-X-STREAM-INF:BANDWIDTH=$rate,RESOLUTION=$size,CODECS=\"avc1.42c00a\"")
                appendLine("$name.m3u8")
                server.files["$name.m3u8"] = buildString {
                    appendLine("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-INDEPENDENT-SEGMENTS")
                    repeat(40) { index ->
                        if (index > 0) appendLine("#EXT-X-DISCONTINUITY")
                        appendLine("#EXTINF:1.0,").appendLine("$name-$index.ts")
                        server.files["$name-$index.ts"] = server.files.getValue("segment0.ts")
                    }
                    appendLine("#EXT-X-ENDLIST")
                }.encodeToByteArray()
            }
        }.encodeToByteArray()
        val stall = CountDownLatch(1)
        val refill = CountDownLatch(1)
        server.onRequest = {
            if (it == "big-5.ts") stall.await(10, TimeUnit.SECONDS)
            if (it == "small-30.ts") refill.await(10, TimeUnit.SECONDS)
        }
        val context = RuntimeEnvironment.getApplication()
        val time = FakeClock(false)
        val selector = StreamTrackSelector(context, StreamVideo(time))
        selector.parameters = selector.parameters.buildUpon().clearViewportSizeConstraints().build()
        val exo = TestExoPlayerBuilder(context)
            .setClock(FakeClock(true))
            .setTrackSelector(selector)
            .setBandwidthMeter(fastConnection)
            .setMediaSourceFactory(LivePackageMediaSourceFactory(DefaultDataSource.Factory(context)))
            .build()
        player = exo
        try {
            exo.setMediaItem(MediaItem.fromUri(server.url("master.m3u8")))
            exo.prepare()
            TestPlayerRunHelper.advance(exo).untilState(Player.STATE_READY)
            TestPlayerRunHelper.advance(exo).untilBackgroundThreadCondition { server.requests("big-5.ts") > 0 }
            time.advanceTime(5_000)
            exo.play()
            TestPlayerRunHelper.advance(exo).untilState(Player.STATE_BUFFERING)
            exo.pause()
            stall.countDown()
            TestPlayerRunHelper.advance(exo).untilState(Player.STATE_READY)
            TestPlayerRunHelper.advance(exo).untilBackgroundThreadCondition {
                server.requests("big-15.ts") > 0 ||
                    (server.requests("small-30.ts") > 0 && exo.totalBufferedDuration >= 20_000)
            }
            assertEquals(0, server.requests("big-15.ts"), "Auto should refill on the smaller picture")
            assertEquals(Resolution.HD, selector.video.prefetch)
            time.advanceTime(20_000)
            refill.countDown()
            TestPlayerRunHelper.advance(exo).untilBackgroundThreadCondition { server.requests("big-35.ts") > 0 }
            assertEquals(Resolution.FULL_HD, selector.video.prefetch)
            assertEquals(Player.STATE_READY, exo.playbackState)
            assertTrue(exo.totalBufferedDuration >= 20_000)
            assertEquals(0, server.requests("big-15.ts"), "no reload at the playhead")
        } finally {
            stall.countDown()
            refill.countDown()
        }
    }

    /** The size the playlist states for the picture that plays; the files themselves all hold the same small one. */
    private fun ExoPlayer.shownPicture() = currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        .flatMap { group -> (0 until group.length).filter(group::isTrackSelected).map(group::getTrackFormat) }
        .single().run { "${width}x$height" }

    /**
     * Opens the film in `hls-surround` until its tracks are known: English in Dolby Atmos and German in AC-3 5.1, each
     * in stereo too. [dolby] is whether the device decodes the surround sound. With [twoResolutions] the playlist has
     * its picture a second time, as a smaller one.
     */
    private fun openSurround(
        parameters: (TrackSelectionParameters) -> TrackSelectionParameters = { it },
        dolby: Boolean = true,
        twoResolutions: Boolean = false,
    ): ExoPlayer {
        for (name in SURROUND_FIXTURE) {
            server.files[name] =
                checkNotNull(javaClass.getResourceAsStream("/hls-surround/$name")) { name }.use { it.readBytes() }
        }
        if (twoResolutions) {
            val main = checkNotNull(server.files["main.m3u8"]).decodeToString()
            server.files["fallback.m3u8"] = main.replace("-main", "-fallback").encodeToByteArray()
            for (name in listOf("init-main.mp4", "segment-main-000000.m4s")) {
                server.files[name.replace("-main", "-fallback")] = checkNotNull(server.files[name])
            }
            server.files["master.m3u8"] = TWO_RESOLUTIONS.encodeToByteArray()
        }
        val clock = FakeClock(true)
        val context = RuntimeEnvironment.getApplication()
        val built = TestExoPlayerBuilder(context)
            .setTrackSelector(StreamTrackSelector(context))
            .setClock(clock)
            .setMediaSourceFactory(LivePackageMediaSourceFactory(DefaultDataSource.Factory(context)))
            .setRenderersFactory { handler, video, audio, _, _ ->
                arrayOf(
                    FakeVideoRenderer(clock.createHandler(handler.looper, null), video),
                    object : FakeAudioRenderer(clock.createHandler(handler.looper, null), audio) {
                        override fun supportsFormat(format: Format): Int =
                            if (dolby || format.sampleMimeType !in DOLBY_FORMATS) {
                                super.supportsFormat(format)
                            } else {
                                RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
                            }
                    },
                )
            }
            .build()
        player = built
        built.trackSelectionParameters = parameters(built.trackSelectionParameters)
        built.setMediaItem(MediaItem.fromUri(server.url("master.m3u8")))
        built.prepare()
        TestPlayerRunHelper.advance(built).untilState(Player.STATE_READY)
        built.play()
        return built
    }

    private fun playAgain(
        exo: ExoPlayer,
        choice: (TrackSelectionParameters.Builder) -> TrackSelectionParameters.Builder,
    ) {
        exo.trackSelectionParameters = choice(exo.trackSelectionParameters.buildUpon()).build()
        exo.seekTo(0)
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_READY)
        TestPlayerRunHelper.advance(exo).untilState(Player.STATE_ENDED)
    }

    private fun ExoPlayer.audioMenu() =
        currentTracks.playable(trackSelectionParameters).filter { it.kind == PlayerTrackKind.AUDIO }

    /**
     * Plays [url] to its end straight from the server, with the track selection [parameters] makes. Besides the
     * fake video and audio renderers it has the app's metadata renderer, as the app's player does.
     */
    private fun playToEnd(url: String, parameters: (TrackSelectionParameters) -> TrackSelectionParameters) {
        player?.release()
        val clock = FakeClock(true)
        val built = TestExoPlayerBuilder(RuntimeEnvironment.getApplication())
            .setClock(clock)
            .setRenderersFactory { handler, video, audio, _, metadata ->
                arrayOf(
                    FakeVideoRenderer(clock.createHandler(handler.looper, null), video),
                    FakeAudioRenderer(clock.createHandler(handler.looper, null), audio),
                    MetadataRenderer(metadata, handler.looper),
                )
            }
            .build()
        player = built
        built.trackSelectionParameters = parameters(built.trackSelectionParameters)
        built.setMediaItem(MediaItem.fromUri(url))
        built.prepare()
        built.play()
        TestPlayerRunHelper.advance(built).untilState(Player.STATE_ENDED)
        assertNull(built.playerError)
    }

    /** No waits between the cache's retries, so a 404 fails at once. */
    private fun cache() = StreamCache(
        root = Path(root.path),
        scope = scope,
        io = Dispatchers.IO,
        maxBytes = MutableStateFlow(CACHE_BYTES),
        retryDelaysMs = emptyList(),
    )

    /** Plays [item] on an ExoPlayer whose media sources are made as [phoneExoPlayer] makes them, reading [cache]. */
    private fun play(cache: StreamCache, item: MediaItem, clock: FakeClock = FakeClock(true)): ExoPlayer {
        val context = RuntimeEnvironment.getApplication()
        val sources = StreamCacheDataSource.Factory(DefaultDataSource.Factory(context)) { cache }
        return TestExoPlayerBuilder(context)
            .setClock(clock)
            .setMediaSourceFactory(LivePackageMediaSourceFactory(sources))
            .build()
            .also { built ->
                player = built
                built.setMediaItem(item, LivePackagePlayer.startPositionMs(item, 0))
                built.prepare()
                built.play()
            }
    }

    private fun play(cache: StreamCache, url: String) = play(cache, MediaItem.fromUri(url))

    /** The fixture's playlist as the server serves a package it still makes: [segments] so far, [ended] once whole. */
    private fun livePlaylist(segments: Int, ended: Boolean) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-TARGETDURATION:1")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        appendLine("#EXT-X-PLAYLIST-TYPE:EVENT")
        repeat(segments) { appendLine("#EXTINF:1.000000,").appendLine("segment$it.ts") }
        if (ended) appendLine("#EXT-X-ENDLIST")
    }

    /** Serves the fixture from the test's resources on localhost, answering 404 for [missing], and counts requests. */
    private class FixtureServer {
        val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        /** Called with each requested file's name, on the server's thread, before it answers. */
        @Volatile var onRequest: (String) -> Unit = {}

        /** What it serves, by file name; a test may add or replace files while it runs. */
        val files = ConcurrentHashMap(
            listOf("index.m3u8", "segment0.ts", "segment1.ts").associateWith { name ->
                checkNotNull(FixtureServer::class.java.getResourceAsStream("/hls/$name")) { "No fixture $name" }
                    .use { it.readBytes() }
            },
        )
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/$VIDEO_ID/") { exchange ->
                val name = exchange.requestURI.path.substringAfterLast('/')
                counts.getOrPut(name, ::AtomicInteger).incrementAndGet()
                onRequest(name)
                val body = files[name]?.takeUnless { name in missing }
                exchange.use {
                    if (body == null) {
                        it.sendResponseHeaders(HTTP_NOT_FOUND, -1)
                    } else {
                        it.sendResponseHeaders(HTTP_OK, body.size.toLong())
                        it.responseBody.write(body)
                    }
                }
            }
            start()
        }

        fun url(name: String) = "http://127.0.0.1:${server.address.port}/$VIDEO_ID/$name"

        fun requests(name: String): Int = counts[name]?.get() ?: 0

        fun stop() = server.stop(0)
    }

    private companion object {
        const val VIDEO_ID = "v1"

        const val ATMOS_SEGMENT = "segment-eac3-0-000000.m4s"
        const val AC3_SEGMENT = "segment-ac3-1-000000.m4s"
        val DOLBY_FORMATS = setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC)

        /**
         * A package the server made of a two-second film, as `master.m3u8?surround=true` lists it, without the smaller
         * rendition of the picture. Its Atmos track is the sample in `server/internal/media/testdata`, repeated.
         */
        val SURROUND_FIXTURE = listOf("main", "audio-0", "audio-1", "eac3-0", "ac3-1")
            .flatMap { listOf("$it.m3u8", "init-$it.mp4", "segment-$it-000000.m4s") } +
            listOf("master.m3u8", "segment-audio-0-000001.m4s", "segment-audio-1-000001.m4s")

        /** [SURROUND_FIXTURE] as an older package lists it with a smaller picture, the only one to state its codecs. */
        val TWO_RESOLUTIONS = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",DEFAULT=YES,LANGUAGE="eng",URI="audio-0.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_2",DEFAULT=NO,LANGUAGE="deu",URI="audio-1.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x536,CODECS="avc1.42c00a,mp4a.40.2",AUDIO="group_audio"
            fallback.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=7000000,RESOLUTION=1920x804,AUDIO="group_audio"
            main.m3u8
        """.trimIndent()

        /**
         * A package as the server makes one, with the sound in its own playlist: two one-second fMP4 segments of
         * 64×36 H.264 and AAC, from `ffmpeg … -f hls -hls_segment_type fmp4 -var_stream_map …`, and a master
         * playlist written by hand with the video as its only variant.
         */
        val AUDIO_FIXTURE = listOf(
            "master.m3u8",
            "main.m3u8",
            "audio.m3u8",
            "init-main.mp4",
            "init-audio.mp4",
            "main-0.m4s",
            "main-1.m4s",
            "audio-0.m4s",
            "audio-1.m4s",
            "audio-2.m4s",
        )
        const val CACHE_BYTES = 64L * 1024 * 1024
        const val HTTP_OK = 200
        const val HTTP_NOT_FOUND = 404

        /** The fixture's length: two one-second segments. */
        const val FIXTURE_MS = 2_000L

        /** The whole video's duration, as the server's probe says while its package is still being made. */
        const val FULL_DURATION_MS = 600_000L

        /** Where a retry resumes, far past what exists of the growing fixture. */
        const val RESTORED_MS = 60_000L

        /** How long the growing playlist stays unchanged: far past stock HLS's 3.5 s, within the app's patience. */
        const val UNCHANGED_MS = 30_000L
    }
}

/** The newest Android SDK that Robolectric (see libs.versions.toml) runs; the app itself targets a newer one. */
internal const val ROBOLECTRIC_SDK = 36
