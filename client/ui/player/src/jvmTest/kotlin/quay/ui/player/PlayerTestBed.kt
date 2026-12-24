package quay.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import quay.api.QuayApiClient
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.ContinuationInterceptor

/**
 * The shared player on a [FakePlayer], for a signed-in profile whose store has a show of two episodes and whose server
 * keeps thumbnails, takes skips and passes them on to SkipDB. Screenshots land beside [PlayerOverlayTest]'s.
 */
@OptIn(ExperimentalTestApi::class)
internal class PlayerTestBed : AutoCloseable {
    private val dbDir: File = Files.createTempDirectory("quay-player").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val screenshots =
        File(System.getProperty("quay.screenshotDir") ?: "build/screenshots", "player").apply { mkdirs() }
    private val remote = TvRemote()

    /** What the player asked the server to change, as `METHOD path body`. */
    val requests = CopyOnWriteArrayList<String>()

    /** What SkipDB makes of the next contribution. */
    var contribution = HttpStatusCode.OK to """{"status":"approved"}"""

    /** While set, the server only answers a change once this completes. */
    var answers: CompletableDeferred<Unit>? = null

    /** The changes the server does not take, by their method. */
    var refused: HttpMethod? = null

    /** Whether the server has thumbnails of the video. */
    var hasThumbnails = true

    /** Duration reported when the player opens the first episode. */
    var durationMs = DURATION_MS

    /** The episode the player went on to. */
    var advanced: PlaybackRequest? = null
        private set

    /** The session the player shows. */
    lateinit var playback: PlayerSession
        private set

    private val api = QuayApiClient(
        SERVER,
        { "quay_secret" },
        MockEngine { request ->
            val path = request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when {
                path.endsWith("/thumbnails.vtt") ->
                    if (hasThumbnails) respond(thumbnailIndex()) else respond("", HttpStatusCode.NotFound)

                path == "/v1/client-config" -> respond("""{"version":"1","skipContributions":true}""", headers = json)

                path.startsWith("/v1/videos/") || path == "/v1/me/settings" -> {
                    val body = (request.body as? TextContent)?.text.orEmpty()
                    requests += "${request.method.value} $path $body".trim()
                    answers?.await()
                    when {
                        request.method == refused -> respond("", HttpStatusCode.ServiceUnavailable)
                        path.endsWith("/contribution") -> respond(contribution.second, contribution.first, json)
                        else -> respond("", HttpStatusCode.NoContent)
                    }
                }

                else -> respond("", HttpStatusCode.NotFound)
            }
        },
    )

    val store: ProfileSyncStore = runBlocking {
        ProfileSyncStore.open(
            PROFILE,
            DatabaseDriverFactory(),
            api,
            { PowerSyncCredentials(endpoint = SERVER, token = "jwt") },
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        ).also { store ->
            val db = store.powerSync
            db.execute("INSERT INTO seasons (id, title_id, number) VALUES ('season', 'show', 1)")
            for (number in 1L..2L) {
                db.execute(
                    "INSERT INTO episodes (id, season_id, title_id, number, name) " +
                        "VALUES (?, 'season', 'show', ?, '{}')",
                    listOf("episode-$number", number),
                )
                db.execute(
                    "INSERT INTO videos (id, title_id, episode_id, state) VALUES (?, 'show', ?, 'ready')",
                    listOf("video-$number", "episode-$number"),
                )
            }
        }
    }

    init {
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components { add(SheetFetcher.Factory()) }.build(),
        )
    }

    override fun close() = runBlocking<Unit> {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        api.close()
        dbDir.deleteRecursively()
    }

    private var revision = 0

    /** The profile's settings, as sync brings them. */
    fun settings(autoplay: Boolean = true, skipTools: Boolean = false) = runBlocking<Unit> {
        store.powerSync.execute(
            "INSERT OR REPLACE INTO profiles (id, username, autoplay_next, skip_tools, updated_at) " +
                "VALUES (?, 'ada', ?, ?, ?)",
            listOf(PROFILE.value, if (autoplay) 1L else 0L, if (skipTools) 1L else 0L, revised()),
        )
    }

    /** A skip of the first episode, or of [video], as sync brings it. */
    fun skip(kind: String, startMs: Long, endMs: Long, source: String = "skipdb", video: String = "video-1") =
        runBlocking<Unit> {
            store.powerSync.execute(
                "INSERT OR REPLACE INTO markers (id, video_id, kind, start_seconds, end_seconds, source, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                listOf("$video-$kind", video, kind, startMs / 1_000.0, endMs / 1_000.0, source, revised()),
            )
        }

    /** The first episode is the last there is. */
    fun withoutNextEpisode() = runBlocking<Unit> { store.powerSync.execute("DELETE FROM videos WHERE id = 'video-2'") }

    private fun revised() = "2026-12-23 01:00:${(revision++).toString().padStart(2, '0')}+00"

    /** Shows the first episode playing from [atMs] on [test]'s screen; from then on the clock only moves when told. */
    fun show(
        test: DesktopComposeUiTest,
        atMs: Long,
        tv: Boolean = false,
        backend: PlayerBackend = ServerBackend,
        extras: PlayerExtras = PlayerExtras.None,
    ): FakePlayer = with(test) {
        val fake = FakePlayer()
        val player = @Composable {
            fake.dispatcher = rememberCoroutineScope().coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            PlayerScreen(
                request = EPISODE.copy(startPositionSeconds = atMs / 1_000.0),
                store = store,
                backend = backend,
                hostScope = scope,
                window = PageWindow,
                close = {},
                newPlayer = fake::newPlayer,
                playNext = { advanced = it },
                extras = { session ->
                    playback = session
                    extras
                },
            )
        }
        // Without the app's font, each system measures the player in one of its own.
        setContent { QuayTheme { if (tv) TvRemoteScope(remote, onExit = {}) { player() } else player() } }
        waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.engine.sessions.isNotEmpty() }
        waitForIdle()
        mainClock.autoAdvance = false
        fake.shown.ready(durationMs)
        // The setting, the skips and the thumbnails come from the database and the server, off the test's clock.
        repeat(SETTLE_ROUNDS) {
            Thread.sleep(SETTLE_MS)
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
        check(fake.shown.playing) { "It does not play" }
        fake
    }

    /** Lets the video play on for [ms], if it plays, or just lets the time pass. */
    fun play(test: DesktopComposeUiTest, fake: FakePlayer, ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, STEP_MS)
            if (fake.shown.playing) fake.shown.advance(step)
            test.mainClock.advanceTimeBy(step)
            test.waitForIdle()
            left -= step
        }
    }

    /** Waits for something off the test's clock, such as the server's answer. */
    fun await(test: DesktopComposeUiTest, what: String, condition: () -> Boolean) =
        test.waitUntil(what, timeoutMillis = OPEN_TIMEOUT_MS) {
            test.mainClock.advanceTimeByFrame()
            condition()
        }

    fun back(test: DesktopComposeUiTest) {
        test.runOnUiThread { remote.back() }
        test.waitForIdle()
    }

    fun capture(test: DesktopComposeUiTest, name: String) {
        val picture = Image.makeFromBitmap(test.onRoot().captureToImage().asSkiaBitmap())
        File(screenshots, "$name.png").writeBytes(checkNotNull(picture.encodeToData(EncodedImageFormat.PNG)).bytes)
    }

    /** Streams from the server, beside its thumbnails. */
    private object ServerBackend : PlayerBackend {
        override suspend fun open(videoId: String) = PlayerStream("$SERVER/stream/$videoId/master.m3u8")
    }

    private object PageWindow : PlayerWindow {
        override val isFullscreen = false
        override val canFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun hideCursorUntilMouseMoves() = Unit
    }

    companion object {
        const val DURATION_MS = 45 * 60 * 1_000L

        /** How far apart the server's thumbnails are. */
        const val THUMBNAIL_MS = 10_000L
        private const val SERVER = "https://quay.example.test"
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val STEP_MS = 50L
        private const val SETTLE_ROUNDS = 12
        private const val SETTLE_MS = 40L
        private val PROFILE = ProfileId("p-1")
        private val EPISODE = PlaybackRequest(
            titleId = "show",
            episodeId = "episode-1",
            videoId = "video-1",
            title = "Severance",
            subtitle = "S1 E1 · Good News About Hell",
        )

        private fun thumbnailIndex() = buildString {
            append("WEBVTT\n")
            for (index in 0 until (DURATION_MS / THUMBNAIL_MS).toInt()) {
                val sheet = (index / PER_SHEET).toString().padStart(3, '0')
                val (x, y) = index % PER_SHEET % COLUMNS * WIDTH to index % PER_SHEET / COLUMNS * HEIGHT
                append("\n${vttTime(index)} --> ${vttTime(index + 1)}\n")
                append("thumbnails-$sheet.jpg#xywh=$x,$y,$WIDTH,$HEIGHT\n")
            }
        }

        private fun vttTime(index: Int): String {
            val seconds = index * THUMBNAIL_MS / 1_000
            val parts = listOf(seconds / 3_600, seconds / 60 % 60, seconds % 60)
            return parts.joinToString(":") { it.toString().padStart(2, '0') } + ".000"
        }

        private const val COLUMNS = 5
        private const val PER_SHEET = 25
        private const val WIDTH = 320
        private const val HEIGHT = 180
    }

    /** Draws the sheet asked for: each of its pictures in a color of its own, [colorAt] its time. */
    private class SheetFetcher(private val sheet: Int) : Fetcher {
        override suspend fun fetch(): ImageFetchResult {
            val surface = Surface.makeRasterN32Premul(WIDTH * COLUMNS, HEIGHT * COLUMNS)
            for (index in 0 until PER_SHEET) {
                val (x, y) = index % COLUMNS * WIDTH.toFloat() to index / COLUMNS * HEIGHT.toFloat()
                val paint = Paint().apply { color = colorAt((sheet * PER_SHEET + index) * THUMBNAIL_MS) }
                surface.canvas.drawRect(Rect.makeXYWH(x, y, WIDTH.toFloat(), HEIGHT.toFloat()), paint)
            }
            val bitmap = org.jetbrains.skia.Bitmap.makeFromImage(surface.makeImageSnapshot())
            return ImageFetchResult(bitmap.asImage(), false, DataSource.MEMORY)
        }

        class Factory : Fetcher.Factory<Uri> {
            override fun create(data: Uri, options: coil3.request.Options, imageLoader: ImageLoader): Fetcher? =
                Regex("""thumbnails-(\d+)[.]jpg$""").find(data.toString())
                    ?.let { SheetFetcher(it.groupValues[1].toInt()) }
        }
    }
}

/** The episode the player shows; the next one's stream opens ahead of its credits. */
internal val FakePlayer.shown: FakePlaybackSession get() = engine.sessions.first()

/** The color of the test's thumbnail that shows [ms] into the video: no two within a few minutes look alike. */
internal fun colorAt(ms: Long): Int {
    val index = (ms / PlayerTestBed.THUMBNAIL_MS).toInt()
    return Color.makeRGB(40 + index * 67 % 200, 40 + index * 101 % 200, 40 + index * 151 % 200)
}

@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.press(key: Key) {
    onRoot().performKeyInput { pressKey(key) }
    waitForIdle()
}

/** A tap on the middle of the video, which counts once a double tap can no longer follow. */
@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.tapVideo() {
    onRoot().performTouchInput { click(center) }
    mainClock.advanceTimeBy(600)
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.tap(label: String) {
    onNodeWithContentDescription(label).performClick()
    mainClock.advanceTimeByFrame()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.shows(label: String): Boolean =
    onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()

@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.tagged(tag: String): List<SemanticsNode> =
    onAllNodesWithTag(tag).fetchSemanticsNodes()

@OptIn(ExperimentalTestApi::class)
internal fun DesktopComposeUiTest.focusedLabel(): String =
    onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config
        ?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()
