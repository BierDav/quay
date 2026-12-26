package quay.ui.shared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import com.materialkolor.hct.Hct
import com.powersync.DatabaseDriverFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import quay.api.QuayApiClient
import quay.data.download.DownloadOrder
import quay.data.download.DownloadState
import quay.data.download.DownloadStatus
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageMapping
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalLanguageSettings
import quay.ui.i18n.LocalQuayLanguage
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.home.rememberHomeLibrary
import quay.ui.shared.screens.AGE_RATING_TAG
import quay.ui.shared.screens.HERO_MORE_TAG
import quay.ui.shared.screens.HERO_WATCH_TAG
import quay.ui.shared.screens.MEDIA_BADGES_TAG
import quay.ui.shared.screens.ProfileChoice
import quay.ui.shared.screens.SharedDownloadsScreen
import quay.ui.shared.screens.SharedHomeScreen
import quay.ui.shared.screens.SharedSearchScreen
import quay.ui.shared.screens.SharedSettingsScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.shared.screens.SharedTitleScreen
import quay.ui.shared.screens.TITLE_HERO_TAG
import quay.ui.shared.screens.TITLE_WATCH_TAG
import quay.ui.shared.screens.contentLanguage
import quay.ui.shared.screens.tmdbLanguageTag
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.theme.QuayTheme
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import coil3.Image as CoilImage

internal const val PROFILE = "01950000-0000-7000-8000-0000000000aa"
internal const val SHOW = "01950000-0000-7000-8000-000000000101"
internal const val MOVIE = "01950000-0000-7000-8000-000000000201"
internal const val MOVIE_VIDEO = "01950000-0000-7000-8000-000000000202"
private const val SEASON = "01950000-0000-7000-8000-000000000111"
internal const val TS = "2026-12-13 04:00:00+00"

internal fun episodeId(n: Int) = "01950000-0000-7000-8000-00000000012$n"
internal fun episodeVideo(n: Int) = "01950000-0000-7000-8000-00000000013$n"

/** Records every platform call the shared screens make, so tests can assert behavior without a device. */
internal class FakePlatform(api: QuayApiClient) : QuayPlatformBridge {
    private val client = api
    override val downloads = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    override val pauseOnMetered = MutableStateFlow(true)
    val retried = mutableListOf<Pair<String, DownloadOrder>>()
    val tracked = mutableSetOf<String>()
    val enqueued = mutableListOf<Pair<String, String>>()
    val played = mutableListOf<PlaybackRequest>()
    val opened = mutableListOf<String>()
    override var playsTrailers = false

    override fun setPauseOnMetered(enabled: Boolean) {
        pauseOnMetered.value = enabled
    }

    override fun isSeriesTracked(titleId: String) = titleId in tracked
    override fun setSeriesTracked(titleId: String, tracked: Boolean) {
        if (tracked) this.tracked += titleId else this.tracked -= titleId
    }

    /** Finished downloads at 1, running ones below. */
    fun setProgress(progress: Map<String, Float>) {
        downloads.value = progress.mapValues { (_, value) ->
            DownloadState(if (value >= 1f) DownloadStatus.DONE else DownloadStatus.DOWNLOADING, value)
        }
    }

    override fun downloadedSizeBytes(videoId: String) = 1_610_612_736L
    override fun enqueueDownload(videoId: String, label: String, order: DownloadOrder) {
        enqueued += videoId to label
        downloads.update { it + (videoId to DownloadState(DownloadStatus.QUEUED, 0f, label)) }
    }

    override fun removeDownload(videoId: String) {
        downloads.update { it - videoId }
    }

    override fun retryDownload(videoId: String, order: DownloadOrder) {
        retried += videoId to order
        downloads.update { current ->
            current[videoId]?.let { current + (videoId to it.copy(status = DownloadStatus.QUEUED, error = null)) }
                ?: current
        }
    }

    override fun play(request: PlaybackRequest) {
        played += request
    }

    override fun openExternalUrl(url: String) {
        opened += url
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = block(client)
}

internal fun mockApi(
    retryHomePage: Boolean = false,
    heroBackdrops: Boolean = false,
    heroOutsideLibrary: Boolean = false,
    /** What the server says a title's reviews are, asked on each request; null when it can't read them. */
    reviews: () -> String? = { """{"items":[]}""" },
    onHomeFeed: () -> Unit = {},
): QuayApiClient {
    val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    val catalog = """
        {"items":[
          {"tmdbId":1,"kind":"show","name":"Catalog Show","originalTitle":"Catalog Show","overview":"A thrilling drama about quiet choices.","voteAverage":7.5,"year":2024},
          {"tmdbId":2,"kind":"movie","name":"Catalog Movie","originalTitle":"Catalog Movie","overview":"A sharp comedy set on the coast.","voteAverage":6.1,"year":2023}
        ]}
    """.trimIndent()
    val hero = """
        {"items":[
          {"tmdbId":10,"kind":"show","name":"Test Show","originalTitle":"Test Show","overview":"A show used by the shared screen tests.","tagline":"Every signal leaves a trace.","genres":["Drama","Thriller"],"year":2024,"voteAverage":8.4,"rottenTomatoes":94,"ageRating":"12","minimumAge":12,"titleId":"$SHOW","previewVideoId":"${episodeVideo(
        1,
    )}","previewStartSeconds":60.0},
          {"tmdbId":20,"kind":"movie","name":"Test Movie","originalTitle":"Test Movie","overview":"A movie used by the shared screen tests.","genres":["Comedy"],"year":2023,"voteAverage":7.2,"rottenTomatoes":52,"titleId":"$MOVIE","previewStartSeconds":0.0}
        ]}
    """.trimIndent().withArtworkIf(heroBackdrops, ::withHeroBackdrops).let {
        if (heroOutsideLibrary) trendingHero else it
    }
    val feed =
        """
        {"rows":[
          {"title":"Top 10 series today","style":"top10","source":"trending/tv/day","items":[
            {"tmdbId":1,"kind":"show","name":"Catalog Show","originalTitle":"Catalog Show","overview":"A thrilling drama.","voteAverage":7.5,"year":2024},
            {"tmdbId":3,"kind":"show","name":"Harbour Line","originalTitle":"Harbour Line","overview":"Crime along the docks.","voteAverage":8.1,"year":2025},
            {"tmdbId":10,"kind":"show","name":"Test Show recommendation","originalTitle":"Test Show","overview":"","voteAverage":8.4,"year":2024}
          ]},
          {"title":"Because you watched Test Show","style":"poster","source":"recs/tv/10","items":[
            {"tmdbId":2,"kind":"movie","name":"Catalog Movie","originalTitle":"Catalog Movie","overview":"A sharp comedy.","voteAverage":6.1,"year":2023}
          ]},
          {"title":"New episodes this week","style":"landscape","source":"chart/tv/on_the_air","items":[
            {"tmdbId":4,"kind":"show","name":"Night Watch","originalTitle":"Night Watch","overview":"After midnight.","voteAverage":7.9,"year":2026}
          ]},
          {"title":"Hidden gems","style":"spotlight","source":"discover/movie?sort_by=vote_average.desc","items":[
            {"tmdbId":5,"kind":"movie","name":"Quiet Tide","originalTitle":"Quiet Tide","overview":"A slow-burn coastal mystery that rewards attention.","voteAverage":8.2,"year":2022}
          ]}
        ]}
        """.trimIndent().withArtworkIf(heroBackdrops, ::withArtwork)
    val categoryPage = """
        {"items":[
          {"tmdbId":1,"kind":"show","name":"Catalog Show","originalTitle":"Catalog Show","overview":"","voteAverage":7.5,"year":2024},
          {"tmdbId":3,"kind":"show","name":"Harbour Line","originalTitle":"Harbour Line","overview":"","voteAverage":8.1,"year":2025}
        ],"page":1,"totalPages":3}
    """.trimIndent()
    val lastCategoryPage = """
        {"items":[
          {"tmdbId":6,"kind":"show","name":"Full List Entry","originalTitle":"Full List Entry","overview":"","voteAverage":7.8,"year":2026}
        ],"page":3,"totalPages":3}
    """.trimIndent()
    val homeFeedReply = homeFeedReplies(feed, retryHomePage)
    val laterCategoryPages = mapOf("2" to """{"items":[],"page":2,"totalPages":3}""", "3" to lastCategoryPage)
    // Answer inline on the caller's thread so responses resume under the UI test's virtual clock.
    val engine = MockEngine.create {
        dispatcher = Dispatchers.Unconfined
        addHandler { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/v1/me/watch-sync") -> respond("""{"linked":false}""", HttpStatusCode.OK, json)

                path.endsWith("/sync-seasons") -> respond("{}", HttpStatusCode.OK, json)

                path.endsWith("/v1/home/hero") -> respond(hero, HttpStatusCode.OK, json)

                path.endsWith("/v1/home/feed") -> {
                    onHomeFeed()
                    val (body, status) = homeFeedReply(request.url.parameters["page"])
                    respond(body, status, json)
                }

                path.endsWith("/v1/catalog/list") -> respond(
                    laterCategoryPages[request.url.parameters["page"]] ?: categoryPage,
                    headers = json,
                )

                path.substringAfterLast('/') in titleReplies -> respond(
                    titleReplies.getValue(path.substringAfterLast('/')),
                    HttpStatusCode.OK,
                    json,
                )

                path.endsWith("/reviews") -> respondReviews(reviews(), json)

                path.contains("/v1/catalog/") -> respond(catalog, HttpStatusCode.OK, json)

                path.contains("/v1/preferences/") -> {
                    val saved = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val reply = JsonObject(saved + ("titleId" to JsonPrimitive(path.substringAfterLast('/'))))
                    respond(reply.toString(), HttpStatusCode.OK, json)
                }

                else -> respond("{}", HttpStatusCode.NotFound, json)
            }
        }
    }
    return QuayApiClient("https://quay.test", { "token" }, engine)
}

/** What the server says about any title, by the last part of the path. */
private val titleReplies = mapOf(
    "trailer" to """{"youtubeId":"TcMBFSGVi1c","name":"Official Trailer"}""",
    "ratings" to """{"rottenTomatoes":87,"ageRating":"16","minimumAge":16}""",
)

private fun MockRequestHandleScope.respondReviews(reviews: String?, headers: Headers): HttpResponseData =
    if (reviews == null) {
        respond("""{"title":"Service Unavailable","status":503}""", HttpStatusCode.ServiceUnavailable, headers)
    } else {
        respond(reviews, HttpStatusCode.OK, headers)
    }

/** A featured title that is not in the library: it has nothing to play, so it offers Explore. */
private val trendingHero = """
    {"items":[
      {"tmdbId":30,"kind":"movie","name":"Trending Film","originalTitle":"Trending Film","overview":"Out this week.","genres":["Drama"],"year":2026,"voteAverage":7.0,"previewStartSeconds":0.0}
    ]}
""".trimIndent()

private fun String.withArtworkIf(enabled: Boolean, add: (String) -> String) = if (enabled) add(this) else this

/** Gives every hero item a backdrop. */
private fun withHeroBackdrops(json: String) = json.replace(""""titleId"""", """"backdrop":"/hero.jpg","titleId"""")

/** Gives every catalog item a poster and a backdrop. */
private fun withArtwork(json: String) =
    json.replace(""""tmdbId":""", """"poster":"/poster.jpg","backdrop":"/backdrop.jpg","tmdbId":""")

private fun homeFeedReplies(feed: String, retry: Boolean): (String?) -> Pair<String, HttpStatusCode> {
    var failedOnce = false
    return { page ->
        when {
            !retry -> feed to HttpStatusCode.OK

            page == null || page == "0" -> """{"rows":[],"nextPage":1}""" to HttpStatusCode.OK

            !failedOnce -> {
                failedOnce = true
                "{}" to HttpStatusCode.ServiceUnavailable
            }

            else -> feed to HttpStatusCode.OK
        }
    }
}

private val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.captureScreenshot(name: String) {
    val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
        .encodeToData(EncodedImageFormat.PNG)
    File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
}

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
internal abstract class SharedScreenFixture {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    protected lateinit var store: ProfileSyncStore
    protected lateinit var platform: FakePlatform

    @BeforeTest
    fun setUp() = runBlocking {
        // Navigation 3's entry lifecycle owners assert they run on Main;
        // an unconfined Main makes the test thread count as Main.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-ui-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        platform = FakePlatform(mockApi())
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    protected val session get() = QuaySession(
        "Ada",
        "https://quay.test",
        store,
        OfflineFirstLibraryRepository(store.session.database),
    )

    // Linux CI renders on the CPU and needs more than a minute; build.gradle.kts raises the outer runTest too.
    // Every wait for idle steps the clock one frame at a time through running animations, drawing each frame,
    // blur and all, on the CPU: the hero's 10-second backdrop zoom alone cost about 625 frames per wait.
    // TestMotion ends animations on their next frame, as Android's animator duration scale of 0 does.
    protected fun render(
        name: String,
        width: Int,
        height: Int,
        waitFor: String,
        content: @Composable () -> Unit,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width, height, effectContext = TestMotion(), testTimeout = 6.minutes) {
        setContent { QuayTheme { Surface(content = content) } }
        try {
            waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithText(waitFor, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
        } finally {
            captureScreenshot(name)
        }
        checks()
    }

    protected fun ComposeUiTest.expect(vararg texts: String) {
        for (text in texts) {
            assertTrue(
                onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                "expected \"$text\" on screen",
            )
        }
    }
}

@OptIn(ExperimentalTestApi::class)
internal class MediaBadgesRenderTest : SharedScreenFixture() {
    @Test
    fun `the hero of a film shows its picture and sound quality at every width`() {
        useFakeArtwork()
        runBlocking {
            store.powerSync.execute("UPDATE titles SET backdrop = '/backdrop.jpg'")
            // A wide film: its black bars are gone.
            store.setMedia(
                MOVIE_VIDEO,
                video(3840, 1600, "dolby_vision"),
                stereo("eng"),
                surround("eng", 6, atmos = true),
            )
        }
        for ((name, width, height) in listOf(
            Triple("narrow", 320, 700),
            Triple("phone", 412, 915),
            Triple("landscape", 915, 412),
            Triple("desktop", 1280, 820),
        )) {
            render("badges-movie-$name", width, height, waitFor = "87%", content = {
                SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
            }) {
                assertEquals(listOf("4K Ultra HD video", "Dolby Vision video", "Dolby Atmos sound"), badges())
                val row = onNodeWithTag(MEDIA_BADGES_TAG).getUnclippedBoundsInRoot()
                assertTrue(row.left >= 0.dp && row.right <= width.dp, "$name: the badges stay on the screen: $row")
                for (badge in badges()) onNodeWithContentDescription(badge).assertIsDisplayed()
                val watch = onNodeWithText("Continue watching").getUnclippedBoundsInRoot()
                assertTrue(row.bottom <= watch.top || row.top >= watch.bottom, "$name: $row lies over $watch")
            }
        }
    }

    @Test
    fun `the hero of a show has the best of its ready episodes, and nothing of the others`() {
        runBlocking {
            store.setMedia(episodeVideo(1), video(1280, 720), stereo("eng"))
            store.setMedia(episodeVideo(2), video(1920, 800, "hdr10"), stereo("eng"))
            store.setMedia(episodeVideo(3), video(1920, 1080), stereo("eng"), surround("eng", 6))
            store.setMedia(episodeVideo(4), video(3840, 2160, "dolby_vision"), surround("eng", 6, atmos = true))
            store.powerSync.execute("UPDATE videos SET state = 'packaging' WHERE id = '${episodeVideo(4)}'")
        }
        render("badges-show", 412, 915, waitFor = "87%", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            assertEquals(listOf("Full HD video", "High dynamic range video", "Dolby surround sound, 5.1"), badges())
        }
    }

    @Test
    fun `a film packaged before surround sound was kept claims none`() {
        // What such a package recorded: the channels of the source, which the server mixed down.
        val mixedDown = """{"codec":"aac","language":"eng","channels":6,"default":true}"""
        runBlocking { store.setMedia(MOVIE_VIDEO, video(1920, 1080), mixedDown) }
        render("badges-older", 412, 915, waitFor = "87%", content = {
            SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            assertEquals(listOf("Full HD video"), badges())
        }
    }

    @Test
    fun `the details show what a film takes and what it is made of`() {
        runBlocking {
            store.setMedia(
                MOVIE_VIDEO,
                video(1920, 800),
                stereo("eng"),
                stereo("deu"),
                stereo("fra"),
                surround("eng", 6, true),
            )
            store.powerSync.execute(
                """UPDATE videos SET subtitles = '[{"language":"fra"},{"language":"deu"}]' WHERE id = '$MOVIE_VIDEO'""",
            )
            store.setStorage(
                MOVIE_VIDEO,
                uploaded = 7_730_000_000,
                video = 2_790_000_000,
                small = 920_000_000,
                stereo = 460_000_000,
                surround = 690_000_000,
            )
        }
        for ((name, width, height) in listOf(Triple("phone", 412, 1800), Triple("desktop", 1280, 1300))) {
            render("details-movie-$name", width, height, waitFor = "Storage", content = {
                TitleTheme(titleColorScheme(Color(0xFFB5522B))) {
                    Surface { SharedTitleScreen(MOVIE, null, store, session.library, platform, {}, {}) }
                }
            }) {
                expect("About", "4.5 GB", "Full HD · English, Deutsch +1")
                val about = onNodeWithText("About").getUnclippedBoundsInRoot()
                val video = onNodeWithText("Video & audio")
                val storage = onNodeWithText("Storage")
                for (row in listOf(video, storage)) {
                    assertTrue(about.bottom < row.getUnclippedBoundsInRoot().top)
                }
                onNodeWithText("720p for slow connections").assertDoesNotExist()
                onNodeWithText("Average bitrate").assertDoesNotExist()
                video.performClick()
                expect(
                    "1920 × 800 · HEVC",
                    "3.7 Mbit/s",
                    "English · AAC / E-AC-3 5.1 Atmos\nDeutsch · AAC\nFrançais · AAC",
                    "Français, Deutsch",
                )
                onNodeWithText("720p for slow connections").assertDoesNotExist()
                storage.performClick()
                expect(
                    "Uploaded as 7.1 GB · 37% saved · 2.7 GB per hour",
                    "720p for slow connections",
                    "Surround sound",
                    "87 KB",
                    "3.7 Mbit/s",
                )
                captureScreenshot("details-movie-$name-open")
                storage.performClick()
                video.performClick()
                onNodeWithText("720p for slow connections").assertDoesNotExist()
                onNodeWithText("Average bitrate").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `the details of a show compare its seasons, and claim no savings there are not`() {
        runBlocking {
            store.powerSync.execute(
                "INSERT INTO seasons (id, title_id, number, name, overview, created_at, updated_at) " +
                    "VALUES ('season-2', '$SHOW', 2, '{}', '{}', '$TS', '$TS')",
            )
            store.powerSync.execute("UPDATE episodes SET season_id = 'season-2' WHERE number > 4")
            for (n in 1..7) {
                val picture = if (n == 1) video(1280, 720) else video(1920, 1080, "hdr10")
                store.setMedia(episodeVideo(n), picture, stereo("eng"))
                store.setStorage(
                    episodeVideo(n),
                    uploaded = 900_000_000,
                    video = 1_150_000_000,
                    small = 330_000_000,
                    stereo = 50_000_000,
                )
            }
        }
        for ((name, width, height) in listOf(Triple("phone", 412, 1980), Triple("desktop", 1280, 1620))) {
            render("details-show-$name", width, height, waitFor = "Storage", content = {
                TitleTheme(titleColorScheme(Color(0xFF1F7F86))) {
                    Surface { SharedTitleScreen(SHOW, null, store, session.library, platform, {}, {}) }
                }
            }) {
                expect("9.9 GB", "Up to Full HD · English")
                onNodeWithText("Season 2").assertDoesNotExist()
                onNodeWithText("Storage").performClick()
                // Larger than its uploads: nothing is saved, and nothing claims so.
                expect("7 episodes · Uploaded as 5.8 GB · 1.7 GB per hour", "Season 2", "5.7 GB", "4.2 GB")
                onNodeWithText("saved", substring = true).assertDoesNotExist()
                onNodeWithText("Video & audio").performClick()
                expect("1920 × 1080 · HEVC · HDR10\n1280 × 720 · HEVC")
                onNodeWithText("4.2 GB").assertIsDisplayed()
                captureScreenshot("details-show-$name-open")
            }
        }
    }

    @Test
    fun `hover previews leave the page in place and keyboard activation keeps details open`() {
        runBlocking {
            store.setMedia(MOVIE_VIDEO, video(3840, 2160), stereo("eng"))
            store.setStorage(MOVIE_VIDEO, uploaded = 800_000_000, video = 500_000_000, small = 0, stereo = 5_000_000)
        }
        render("details-interactions", 1000, 1140, waitFor = "Storage", content = {
            SharedTitleScreen(MOVIE, null, store, session.library, platform, {}, {})
        }) {
            val video = onNodeWithText("Video & audio")
            val storage = onNodeWithText("Storage")
            val bounds = storage.getUnclippedBoundsInRoot()
            storage.performMouseInput { moveTo(center) }
            mainClock.advanceTimeBy(500)
            onNodeWithText("Stereo sound").assertIsDisplayed()
            assertEquals(bounds, storage.getUnclippedBoundsInRoot())
            video.performMouseInput { moveTo(center) }
            mainClock.advanceTimeBy(500)
            onNodeWithText("Stereo sound").assertDoesNotExist()
            onNodeWithText("3840 × 2160 · HEVC").assertIsDisplayed()
            video.performClick()
            video.performMouseInput { moveTo(Offset(-10f, -10f)) }
            mainClock.advanceTimeBy(500)
            onNodeWithText("3840 × 2160 · HEVC").assertIsDisplayed()
            video.requestFocus()
            video.performKeyInput { pressKey(Key.Escape) }
            onNodeWithText("Average bitrate").assertDoesNotExist()
            storage.requestFocus()
            storage.performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Stereo sound").assertIsDisplayed()
            storage.performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Stereo sound").assertDoesNotExist()
        }
    }

    @Test
    fun `tapping at the bottom of a short phone reveals the expanded rows`() {
        runBlocking {
            store.setMedia(MOVIE_VIDEO, video(3840, 1600, "dolby_vision"), stereo("eng"), surround("eng", 6, true))
            store.setStorage(MOVIE_VIDEO, 7_000_000_000, 3_900_000_000, 500_000_000, 220_000_000, 400_000_000)
        }
        val navigation = 84.dp
        render("details-narrow", 320, 640, waitFor = "87%", content = {
            CompositionLocalProvider(LocalPagePadding provides PaddingValues(bottom = navigation)) {
                SharedTitleScreen(MOVIE, null, store, session.library, platform, {}, {})
            }
        }) {
            val scroll = hasScrollToIndexAction()
            onNode(scroll and !hasAnyAncestor(scroll)).performScrollToNode(hasText("Storage"))
            val storage = onNodeWithText("Storage")
            storage.performScrollTo()
            storage.performTouchInput { click() }
            val last = onNodeWithText("87 KB")
            last.assertIsDisplayed()
            assertTrue(last.getUnclippedBoundsInRoot().bottom <= 640.dp - navigation)
            storage.performTouchInput { click() }
            onNodeWithText("Video & audio").performTouchInput { click() }
            onNodeWithText("3840 × 1600 · HEVC · Dolby Vision").assertIsDisplayed()
            val audio = onNodeWithText("English · AAC / E-AC-3 5.1 Atmos")
            audio.assertIsDisplayed()
            assertTrue(audio.getUnclippedBoundsInRoot().bottom <= 640.dp - navigation)
            captureScreenshot("details-narrow-open")
        }
    }

    @Test
    fun `the catalogue stands alone until video and storage information arrive`() {
        render("details-catalogue", 412, 1500, waitFor = "About", content = {
            SharedTitleScreen(MOVIE, null, store, session.library, platform, {}, {})
        }) {
            expect("Original title", "Release year", "Runtime")
            onNodeWithText("Video & audio").assertDoesNotExist()
            onNodeWithText("Storage").assertDoesNotExist()
            runBlocking { store.setMedia(MOVIE_VIDEO, video(1920, 800), stereo("deu")) }
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("Full HD · Deutsch").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Video & audio").performClick()
            expect("1920 × 800 · HEVC", "Deutsch · AAC")
            onNodeWithText("Average bitrate").assertDoesNotExist()
            onNodeWithText("Storage").assertDoesNotExist()
        }
    }

    /** What the hero's badges say to a screen reader. */
    private fun ComposeUiTest.badges(): List<String> =
        onAllNodes(hasAnyAncestor(hasTestTag(MEDIA_BADGES_TAG)), useUnmergedTree = true).fetchSemanticsNodes()
            .mapNotNull { it.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() }
}

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
internal class SharedScreensRenderTest : SharedScreenFixture() {
    @Test
    fun `phone and desktop shells render the same shared home`() {
        for ((name, size) in listOf("phone" to (412 to 2000), "desktop" to (1280 to 1600))) {
            render("home-$name", size.first, size.second, waitFor = "Top 10 series today", content = {
                val viewModel = remember { HomeViewModel(session.library) }
                // The same call on both: the window's width alone picks the bottom bar or the rail.
                QuayApp(viewModel, session, platform, applyTheme = false)
            }) {
                expect(
                    "94%",
                    "Continue watching",
                    "S1 E2 · Second",
                    "Your library",
                    "Top 10 series today",
                    "Search",
                    "Downloads",
                )
                assertTrue(
                    onAllNodesWithText("For you", useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
                    "top filter chips should be removed",
                )
                if (name == "desktop") {
                    assertTrue(onNodeWithText("Account").getUnclippedBoundsInRoot().bottom > 1_550.dp)
                }
            }
        }
    }

    @Test
    fun `a landscape phone with a hole-punch camera centres the rail and runs Home under the cutout`() {
        useFakeArtwork()
        platform = FakePlatform(mockApi(heroBackdrops = true))
        // A Pixel turned with its camera on the left: cutout, status bar on top, gesture bar below.
        val insets = WindowInsets(left = 44.dp, top = 24.dp, bottom = 16.dp)
        render("home-landscape-cutout", 915, 412, waitFor = "More", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false, windowInsets = insets)
        }) {
            val home = onNodeWithText("Home", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val account = onNodeWithText("Account", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue(home.left > 44.dp, "the rail's items clear the cutout: $home")
            assertTrue(account.bottom < 412.dp - 16.dp - 40.dp, "Account stays with the centred group: $account")
            // The hero runs from the window's physical edge, under the cutout and the rail.
            assertEquals(0.dp, onNodeWithTag(quay.ui.shared.screens.HOME_HERO_TAG).getUnclippedBoundsInRoot().left)
        }
    }

    @Test
    fun `home continues past an empty page and retries a failed request`() {
        platform = FakePlatform(mockApi(retryHomePage = true))
        render("home-feed-retry", 412, 1600, waitFor = "Retry suggestions", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            onNodeWithText("Retry suggestions").performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("Top 10 series today").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun `category arrow opens the full paginated list`() {
        var feedLoads = 0
        platform = FakePlatform(mockApi(onHomeFeed = { feedLoads++ }))
        render("category-list", 412, 1600, waitFor = "Top 10 series today", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            onNodeWithContentDescription("See all Top 10 series today").performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("Full List Entry", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
            expect("Top 10 series today", "Catalog Show", "Harbour Line", "Full List Entry")
            captureScreenshot("category-list")
            onNodeWithContentDescription("Back").performClick()
            waitForIdle()
            expect("Top 10 series today")
            assertEquals(1, feedLoads)
        }
    }

    @Test
    fun `the library page shows its titles wherever it is scrolled, with Home under it`() {
        addFilms()
        render("library-far-down", 412, 2000, waitFor = "Your library", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            onNodeWithContentDescription("See all Your library").performScrollTo().performClick()
            // Home stays in use under the page, and its row asks for the first titles whenever its list changes.
            for ((row, title) in listOf(0 to "Film 1990", 600 to "Film 0800", 950 to "Film 0100", 0 to "Film 1990")) {
                onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(row)
                waitForText(title)
            }
            captureScreenshot("library-far-down")
        }
    }

    @Test
    fun `the library page shows its titles after a jump while a sync changes another`() {
        addFilms()
        render("library-jump", 412, 2000, waitFor = "Your library", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            onNodeWithContentDescription("See all Your library").performScrollTo().performClick()
            val list = onAllNodes(hasScrollToIndexAction()).onFirst()
            // The list is loaded again around the place it is just leaving, and nothing it shows there has changed.
            for (wait in List(12) { 5L + it % 6 * 5 }) {
                list.performScrollToIndex(0)
                waitForText("Film 1990")
                runBlocking {
                    store.powerSync.execute("UPDATE titles SET backdrop = '/changed-$wait.jpg' WHERE id = 'film-0400'")
                }
                Thread.sleep(wait)
                list.performScrollToIndex(600)
                waitForText("Film 0800")
            }
        }
    }

    private fun ComposeUiTest.waitForText(text: String) = waitUntil(timeoutMillis = 10_000) {
        onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun `a title opened far down the library page has its name in its page's first frame`() {
        useFakeArtwork()
        addFilms()
        render("title-from-far-down", 412, 2000, waitFor = "Your library", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            onNodeWithContentDescription("See all Your library").performScrollTo().performClick()
            onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(600)
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("Film 0800", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
            mainClock.autoAdvance = false
            onNodeWithText("Film 0800", useUnmergedTree = true).performClick()
            val page = hasTestTag(TITLE_HERO_TAG)
            var frames = 0
            while (onAllNodes(page).fetchSemanticsNodes().isEmpty() && frames++ < 60) mainClock.advanceTimeByFrame()
            captureScreenshot("title-from-far-down")
            onNode(hasText("Film 0800") and hasAnyAncestor(page), useUnmergedTree = true).assertExists()
            mainClock.autoAdvance = true
        }
    }

    private fun addFilms() = runBlocking {
        store.powerSync.execute(
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 2000) " +
                "INSERT INTO titles (id, kind, original_title, added_at, backdrop) " +
                "SELECT printf('film-%04d', i), 'movie', printf('Film %04d', i), '$TS', '/backdrop.jpg' FROM n",
        )
    }

    @Test
    fun `a newly synced dislike hides a hero and recommendation without refetching Home`() {
        var feedLoads = 0
        platform = FakePlatform(mockApi(onHomeFeed = { feedLoads++ }))
        render("home-after-dislike", 1280, 1600, waitFor = "Test Show recommendation", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            expect("94%")
            onNodeWithText("More").performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("About").fetchSemanticsNodes().isNotEmpty()
            }
            runBlocking {
                store.powerSync.execute(
                    """
                    INSERT INTO title_preferences (id, profile_id, title_id, watchlisted, watched, rating, created_at, updated_at)
                    VALUES ('dislike-show', '$PROFILE', '$SHOW', 0, 0, -1, '$TS', '$TS')
                    """.trimIndent(),
                )
            }
            onNodeWithContentDescription("Back").performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("52%").fetchSemanticsNodes().isNotEmpty()
            }
            expect("Top 10 series today")
            assertTrue(onAllNodesWithText("Test Show recommendation").fetchSemanticsNodes().isEmpty())
            assertEquals(1, feedLoads)
        }
    }

    @Test
    fun `featured show waits for episode metadata before starting normal playback`() {
        runBlocking { store.powerSync.execute("DELETE FROM episodes WHERE title_id = '$SHOW'") }
        render("home-hero-before-episode-sync", 412, 1600, waitFor = "More", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            onNodeWithTag(HERO_WATCH_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("About").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(platform.played.isEmpty())
        }
    }

    @Test
    fun `the hero continues a started show at its next episode, then starts a fresh one at the first`() {
        render("home-hero-continue", 412, 915, waitFor = "S1 · E2", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            val watch = onNodeWithTag(HERO_WATCH_TAG)
            watch.assertTextContains("Continue watching").assertTextContains("S1 · E2")
            // Ratings, not the year or genres: the Tomatometer and the age badge.
            expect("94%", "12+")
            onNodeWithTag(AGE_RATING_TAG, useUnmergedTree = true).assertContentDescriptionEquals("Rated 12+")
            assertTrue(onAllNodesWithText("Drama", substring = true).fetchSemanticsNodes().isEmpty(), "no genres")
            // Previews play muted, with no button to unmute them.
            assertTrue(
                onAllNodesWithContentDescription("mute preview", substring = true, ignoreCase = true)
                    .fetchSemanticsNodes().isEmpty(),
            )
            val more = onNodeWithTag(HERO_MORE_TAG)
            more.assertTextEquals("More")
            val watchBounds = watch.getUnclippedBoundsInRoot()
            val moreBounds = more.getUnclippedBoundsInRoot()
            assertEquals(watchBounds.bottom - watchBounds.top, moreBounds.bottom - moreBounds.top, "as tall as Watch")
            assertEquals(
                watch.getUnclippedBoundsInRoot().top,
                more.getUnclippedBoundsInRoot().top,
                "More sits level with the watch button",
            )
            watch.performClick()
            waitForIdle()
            assertEquals(episodeId(2), platform.played.single().episodeId)

            runBlocking { store.powerSync.execute("DELETE FROM progress WHERE title_id = '$SHOW'") }
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithText("Start watching", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag(HERO_WATCH_TAG).assertTextContains("Start watching").assertTextContains("S1 · E1")
            onNodeWithTag(HERO_WATCH_TAG).performClick()
            waitForIdle()
            assertEquals(episodeId(1), platform.played.last().episodeId)
        }
    }

    @Test
    fun `a featured title outside the library offers a compact Explore`() {
        platform = FakePlatform(mockApi(heroOutsideLibrary = true))
        render("home-hero-explore", 412, 915, waitFor = "Explore", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false)
        }) {
            val explore = onNodeWithText("Explore").getUnclippedBoundsInRoot()
            assertTrue(explore.right - explore.left < 200.dp, "Explore wraps its label: $explore")
            assertTrue(abs((explore.left + explore.right).value / 2 - 206f) < 1f, "Explore is centred: $explore")
            assertTrue(onAllNodesWithTag(HERO_MORE_TAG).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun `hero and title page render at phone portrait, phone landscape and desktop widths`() {
        useFakeArtwork()
        runBlocking { store.powerSync.execute("UPDATE titles SET backdrop = '/backdrop.jpg'") }
        platform = FakePlatform(mockApi(heroBackdrops = true))
        val sizes = listOf(
            Triple("portrait", 412 to 915, WindowInsets(top = 24.dp, bottom = 24.dp)),
            Triple("landscape", 915 to 412, WindowInsets(left = 44.dp, top = 24.dp, bottom = 16.dp)),
            Triple("desktop", 1280 to 820, WindowInsets(0.dp)),
        )
        for ((name, size, insets) in sizes) {
            render("polish-home-$name", size.first, size.second, waitFor = "More", content = {
                val viewModel = remember { HomeViewModel(session.library) }
                QuayApp(viewModel, session, platform, applyTheme = false, windowInsets = insets)
            }) {
                expect("12+", "94%")
            }
            render("polish-title-$name", size.first, size.second, waitFor = "16+", content = {
                SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
            }) {
                val trailer = onNodeWithText("Trailer").getUnclippedBoundsInRoot()
                // Without a TMDB logo the name stands in for it.
                val logo = onAllNodesWithText("Test Show", useUnmergedTree = true)[0].getUnclippedBoundsInRoot()
                assertTrue(trailer.bottom <= logo.top, "$name: the trailer sits above the logo: $trailer, $logo")
            }
        }
    }

    @Test
    fun `title screen resumes at the next episode and starts the smart download window`() {
        render("title-show", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            expect(
                "Continue watching",
                "S1 · E2",
                "7 episodes",
                "About",
                "87%",
                "16+",
                "2024 · 1 season",
            )
            onNodeWithContentDescription("Keep next 5").performClick()
            waitForIdle()
        }
        assertTrue(SHOW in platform.tracked, "keep next is on")
        // Episode 1 is watched, so the five-episode window starts at the resume point.
        assertEquals((2..6).map(::episodeVideo), platform.enqueued.map { it.first })
        assertEquals("Test Show S1E2", platform.enqueued.first().second)
    }

    @Test
    fun `playing an episode of a tracked show rotates the download window`() {
        platform.tracked += SHOW
        platform.setProgress(mapOf(episodeVideo(1) to 1f, episodeVideo(2) to 1f))
        render("title-show-play", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            onAllNodesWithText("Continue watching")[0].performClick()
            waitUntil(timeoutMillis = 5_000) { platform.enqueued.size == 4 }
        }
        assertEquals(episodeVideo(2), platform.played.single().videoId)
        assertTrue(episodeVideo(1) !in platform.downloads.value, "episodes before the resume point are removed")
        assertEquals((3..6).map(::episodeVideo), platform.enqueued.map { it.first })
    }

    @Test
    fun `playing with a full download window queues nothing extra`() {
        platform.tracked += SHOW
        platform.setProgress((2..6).associate { episodeVideo(it) to 1f })
        render("title-show-full-window", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            onAllNodesWithText("Continue watching")[0].performClick()
            waitForIdle()
        }
        assertEquals(episodeVideo(2), platform.played.single().videoId)
        assertEquals(emptyList(), platform.enqueued)
    }

    @Test
    fun `keep next is a plain switch on the show`() {
        platform.tracked += SHOW
        platform.setProgress(mapOf(episodeVideo(2) to 0.5f, episodeVideo(3) to 1f))
        render("title-show-tracked", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            expect("Keep next 5")
            onNodeWithContentDescription("Keep next 5").performClick()
            waitForIdle()
            expect("Keep next 5")
        }
        assertEquals(emptyMap(), platform.downloads.value, "turning keep next off deletes the show's downloads")
        assertTrue(SHOW !in platform.tracked)
        assertEquals(emptyList(), platform.enqueued)
    }

    @Test
    fun `movie title screen offers download and trailer`() {
        render("title-movie", 412, 1300, waitFor = "87%", content = {
            SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            expect("Continue watching", "Watchlisted", "Trailer", "87%", "16+", "2023 · 1 h 41 min", "Like")
            onNodeWithContentDescription("Like").performClick()
            waitForIdle()
            expect("Liked")
            onNodeWithContentDescription("Download").performClick()
            onAllNodesWithText("Trailer")[0].performClick()
            waitForIdle()
        }
        assertEquals(listOf(MOVIE_VIDEO to "Test Movie"), platform.enqueued)
        // The browser cannot stream YouTube itself, so it opens the trailer TMDB names.
        assertEquals("https://www.youtube.com/watch?v=TcMBFSGVi1c", platform.opened.single())
        assertTrue(platform.played.isEmpty())
        render("title-movie-desktop", 1280, 820, waitFor = "87%", content = {
            SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            onNodeWithText("Continue watching").assertIsDisplayed()
            onNodeWithText("Trailer").assertIsDisplayed()
            platform.playsTrailers = true
            onNodeWithText("Trailer").performClick()
            waitForIdle()
        }
        assertEquals(
            PlaybackRequest(MOVIE, null, "TcMBFSGVi1c", "Test Movie", "Official Trailer", trailer = true),
            platform.played.single(),
        )
    }

    @Test
    fun `settings screen offers watch sync and metered downloads`() {
        render("account", 412, 1400, waitFor = "Link account", content = {
            val profiles = session.profiles.copy(
                choices = listOf(ProfileChoice(session.store.profileId.value, session.name, session.server)),
            )
            SharedSettingsScreen(profiles, onBack = {}, session = session, platform = platform)
        }) {
            expect("Ada", "quay.test", "Pause downloads on metered networks", "SerienStream (s.to)", "Sign out")
            onNode(isToggleable()).performClick()
            waitForIdle()
        }
        assertEquals(false, platform.pauseOnMetered.value)
    }

    @Test
    fun `settings screen picks this device's language`() {
        val stored = InMemoryLanguageStore()
        val settings = LanguageSettings(stored)
        render("account-language", 412, 2000, waitFor = "Deutsch (Österreich)", content = {
            CompositionLocalProvider(LocalLanguageSettings provides settings) {
                SharedSettingsScreen(session.profiles, onBack = {}, session = session, platform = platform)
            }
        }) {
            expect("Language", "Device language", "English", "Deutsch")
            onNodeWithText("Deutsch (Österreich)").performClick()
            waitForIdle()
            assertEquals("de-AT", settings.selectedTag.value)
            assertEquals("de-AT", stored.load())
            onNodeWithText("Device language").performClick()
            waitForIdle()
        }
        assertEquals(null, settings.selectedTag.value)
        assertEquals(null, stored.load())
    }

    @Test
    fun `catalog text and API requests follow the chosen language`() {
        var seen: Pair<String, String>? = null
        render("language-probe", 200, 200, waitFor = "probe", content = {
            CompositionLocalProvider(LocalQuayLanguage provides LanguageMapping.resolve("de-AT", "en-US")) {
                seen = contentLanguage() to tmdbLanguageTag()
                Text("probe")
            }
        }) {}
        assertEquals("de" to "de-DE", seen)
    }

    @Test
    fun `downloads screen groups a show's kept episodes and shows what each one is doing`() {
        platform.tracked += SHOW
        platform.downloads.value = mapOf(
            MOVIE_VIDEO to DownloadState(DownloadStatus.DONE, 1f),
            episodeVideo(3) to DownloadState(
                DownloadStatus.DOWNLOADING,
                0.5f,
                bytesPerSecond = 3_145_728L,
                bytes = 512L * MIB,
                totalBytes = 1_024L * MIB,
            ),
            episodeVideo(4) to DownloadState(DownloadStatus.DONE, 1f),
            episodeVideo(5) to DownloadState(
                DownloadStatus.FAILED,
                0.25f,
                error = "No connection to the server",
                bytes = 256L * MIB,
                totalBytes = 1_024L * MIB,
            ),
            episodeVideo(6) to DownloadState(DownloadStatus.WAITING_FOR_STREAM, 0.1f),
        )
        render("downloads", 412, 1100, waitFor = "Test Movie", content = {
            SharedDownloadsScreen(store, platform, onOpenTitle = {})
        }) {
            expect(
                // Two finished downloads of 1.5 GB each, plus what the running and failed ones saved.
                "3.7 GB on this device, about 1.2 GB still to download",
                "Test Show",
                "Keeps the next 5 episodes",
                "1 of 4 downloaded · 2.2 GB · Downloading · 3.0 MB/s · 1 failed",
                "S1 E3 · Third",
                "50% • 512 MB of 1.0 GB • 3.0 MB/s",
                "25% • 256 MB of 1.0 GB • No connection to the server",
                "10% • Paused while you stream",
                "1.5 GB",
            )
            // The show's episodes have no controls of their own: one retry and one stop for the show, one delete
            // for the film.
            assertEquals(1, onAllNodesWithContentDescription("Retry download").fetchSemanticsNodes().size)
            assertEquals(1, onAllNodesWithContentDescription("Delete download").fetchSemanticsNodes().size)
            assertEquals(0, onAllNodesWithContentDescription("Cancel download").fetchSemanticsNodes().size)
            onNodeWithContentDescription("Retry download").performClick()
            waitForIdle()
            // With its place among the show's episodes, should it have kept none on disk.
            assertEquals(listOf(episodeVideo(5) to DownloadOrder(SHOW, 1, 5)), platform.retried)
            onNodeWithContentDescription("Stop downloading this show").performClick()
            waitForIdle()
            expect("Test Movie")
        }
        assertTrue(SHOW !in platform.tracked, "stopping the show turns its keep next off")
        assertEquals(setOf(MOVIE_VIDEO), platform.downloads.value.keys)
    }

    @Test
    fun `playing an episode from the downloads page moves the keep next window`() {
        platform.tracked += SHOW
        platform.setProgress((3..7).associate { episodeVideo(it) to 1f })
        render("downloads-play", 412, 1100, waitFor = "S1 E4 · Fourth", content = {
            SharedDownloadsScreen(store, platform, onOpenTitle = {})
        }) {
            onNodeWithText("S1 E4 · Fourth").performClick()
            waitUntil(timeoutMillis = 5_000) { episodeVideo(3) !in platform.downloads.value }
        }
        assertEquals(episodeVideo(4), platform.played.single().videoId)
        // Episodes 4 to 7 are left and the show has no eighth, so nothing more downloads.
        assertEquals(emptyList(), platform.enqueued)
    }

    @Test
    fun `search and sign in render`() {
        render("search", 412, 915, waitFor = "Catalog Movie", content = {
            SharedSearchScreen(platform, onOpenTitle = {})
        }) {
            expect("Trending now", "Catalog Show")
        }
        render("sign-in", 412, 915, waitFor = "Sign in to Quay", content = {
            SharedSignInScreen(server = "https://quay.test", error = null, onSignIn = {})
        }) {
            expect("Continue to sign in")
        }
    }

    @Test
    fun `while the server can't be reached the search finds titles of the library and opens them`() {
        val offline = MockEngine.create {
            dispatcher = Dispatchers.Unconfined
            addHandler { throw IOException("offline") }
        }
        platform = FakePlatform(QuayApiClient("https://quay.test", { "secret" }, offline))
        val opened = mutableListOf<String>()
        // The TV passes only the library: its cards have no menu.
        for (cardMenus in listOf(store, null)) {
            render("search-offline", 412, 915, waitFor = "Search movies and shows", content = {
                SharedSearchScreen(platform, onOpenTitle = opened::add, store = cardMenus, library = store)
            }) {
                onNodeWithText("Search movies and shows").performTextInput("mov tes")
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Test Movie").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(0, onAllNodesWithText("Test Show").fetchSemanticsNodes().size)
                onNodeWithText("Test Movie").performClick()
                waitForIdle()
            }
        }
        assertEquals(listOf(MOVIE, MOVIE), opened)
    }

    @Test
    fun `desktop search shortcut opens search focused and keeps the query on repeat`() {
        val searchRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        render("search-desktop", 1280, 820, waitFor = "More", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(
                viewModel,
                session,
                platform,

                applyTheme = false,
                searchRequests = searchRequests,
            )
        }) {
            searchRequests.tryEmit(Unit)
            waitForIdle()
            val field = onNodeWithText("Search movies and shows")
            field.assertIsFocused().performTextInput("Harbour")
            searchRequests.tryEmit(Unit)
            waitForIdle()
            onNodeWithText("Harbour").assertIsFocused()
            captureScreenshot("search-desktop")
        }
    }

    @OptIn(InternalComposeTracingApi::class)
    @Test
    fun `a back swipe from a title to Home recomposes neither screen`() {
        useFakeArtwork()
        platform = FakePlatform(mockApi(heroBackdrops = true))
        val swipe = BackSwipe()
        val compositions = mutableListOf<String>()
        Composer.setTracer(
            object : CompositionTracer {
                override fun isTraceInProgress() = true

                override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                    compositions += info.substringBefore(" (")
                }

                override fun traceEventEnd() = Unit
            },
        )
        // Home and the title settle without drawing the hero's 10-second zoom frame by frame; the swipe animates.
        val motion = TestMotion()
        try {
            runDesktopComposeUiTest(1280, 820, effectContext = motion, testTimeout = 6.minutes) {
                setContent {
                    WithBackInput(swipe) {
                        QuayTheme {
                            Surface {
                                val viewModel = remember { HomeViewModel(session.library) }
                                QuayApp(viewModel, session, platform, applyTheme = false)
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithText("More").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("More").performClick()
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                motion.scale = 1f
                mainClock.autoAdvance = false
                repeat(30) { mainClock.advanceTimeByFrame() }

                // Home waits composed under the title, so following the fingers only moves layers.
                compositions.clear()
                swipe.start()
                for (step in 1..20) {
                    swipe.move(step / 40f)
                    mainClock.advanceTimeByFrame()
                }
                assertTrue(compositions.size < 100, "a swipe composed ${compositions.size} times")
                assertScreensSkipped(compositions)

                // Going back changes which page is on top, not what either page shows.
                compositions.clear()
                swipe.complete()
                mainClock.advanceTimeByFrame()
                assertTrue(compositions.size < 200, "going back composed ${compositions.size} times")
                assertScreensSkipped(compositions)
            }
        } finally {
            Composer.setTracer(
                object : CompositionTracer {
                    override fun isTraceInProgress() = false

                    override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) = Unit

                    override fun traceEventEnd() = Unit
                },
            )
        }
    }

    private fun assertScreensSkipped(compositions: List<String>) {
        val screens = compositions.filter { name ->
            listOf("SharedHomeScreen", "HomeScreenBody", "SharedTitleScreen", "TitleHero", "EpisodeCard")
                .any { name.endsWith(".$it") }
        }
        assertTrue(screens.isEmpty(), "screens recomposed: $screens")
    }
}

internal suspend fun seed(store: ProfileSyncStore) {
    val db = store.powerSync
    db.execute(
        """
        INSERT INTO titles (id, kind, tmdb_id, imdb_id, original_title, original_language, name, overview, tagline,
            genres, year, runtime_minutes, poster, backdrop, logo, status, fetched_at, added_at, updated_at)
        VALUES
        ('$SHOW', 'show', 10, NULL, 'Test Show', 'en', '{"en":"Test Show"}',
         '{"en":"A show used by the shared screen tests."}', '{}', '[{"en":"Drama"}]', 2024, NULL,
         '{}', NULL, '{}', 'Returning Series', '$TS', '$TS', '$TS'),
        ('$MOVIE', 'movie', 20, NULL, 'Test Movie', 'en', '{"en":"Test Movie"}',
         '{"en":"A movie used by the shared screen tests."}', '{}', '[{"en":"Comedy"}]', 2023, 101,
         '{}', NULL, '{}', 'Released', '$TS', '$TS', '$TS')
        """.trimIndent(),
    )
    db.execute(
        """
        INSERT INTO seasons (id, title_id, number, name, overview, poster, air_date, created_at, updated_at)
        VALUES ('$SEASON', '$SHOW', 1, '{"en":"Season 1"}', '{}', NULL, NULL, '$TS', '$TS')
        """.trimIndent(),
    )
    listOf("First", "Second", "Third", "Fourth", "Fifth", "Sixth", "Seventh").forEachIndexed { i, name ->
        val n = i + 1
        db.execute(
            """
            INSERT INTO episodes (id, season_id, title_id, number, name, overview, still, air_date, runtime_minutes,
                created_at, updated_at)
            VALUES ('${episodeId(n)}', '$SEASON', '$SHOW', $n, '{"en":"$name"}', '{}', NULL, NULL, 50, '$TS', '$TS')
            """.trimIndent(),
        )
        db.execute(
            """
            INSERT INTO videos (id, title_id, episode_id, state, size_bytes, duration_seconds, video, audio, subtitles,
                created_at, updated_at)
            VALUES ('${episodeVideo(n)}', '$SHOW', '${episodeId(n)}', 'ready', 1, 3000, NULL, '[]', '[]', '$TS', '$TS')
            """.trimIndent(),
        )
    }
    db.execute(
        """
        INSERT INTO videos (id, title_id, episode_id, state, size_bytes, duration_seconds, video, audio, subtitles,
            created_at, updated_at)
        VALUES ('$MOVIE_VIDEO', '$MOVIE', NULL, 'ready', 1, 6000, NULL, '[]', '[]', '$TS', '$TS')
        """.trimIndent(),
    )
    db.execute(
        """
        INSERT INTO progress (id, profile_id, title_id, episode_id, position_seconds, duration_seconds,
            duration_updated_at, watched, created_at, updated_at)
        VALUES
        ('p1', '$PROFILE', '$SHOW', '${episodeId(1)}', 3000, 3000, NULL, 1, '$TS', '2026-12-13 05:00:00+00'),
        ('p2', '$PROFILE', '$SHOW', '${episodeId(2)}', 900, 3000, NULL, 0, '$TS', '2026-12-13 06:00:00+00'),
        ('p3', '$PROFILE', '$MOVIE', NULL, 3000, 6000, NULL, 0, '$TS', '2026-12-13 04:30:00+00')
        """.trimIndent(),
    )
    db.execute(
        """
        INSERT INTO title_preferences (id, profile_id, title_id, watchlisted, watched, rating, created_at, updated_at)
        VALUES ('w1', '$PROFILE', '$MOVIE', 1, 0, NULL, '$TS', '$TS')
        """.trimIndent(),
    )
}

/** Has the ready video [id] carry [video] and [audio], as the server records them. */
internal suspend fun ProfileSyncStore.setMedia(id: String, video: String, vararg audio: String) {
    powerSync.execute("UPDATE videos SET video = '$video', audio = '[${audio.joinToString()}]' WHERE id = '$id'")
}

internal suspend fun ProfileSyncStore.setStorage(
    id: String,
    uploaded: Long,
    video: Long,
    small: Long,
    stereo: Long,
    surround: Long = 0,
) {
    val storage = """{"video":$video,"small":$small,"stereo":$stereo,"surround":$surround,"subtitles":90000}"""
    powerSync.execute("UPDATE videos SET storage = '$storage', size_bytes = $uploaded WHERE id = '$id'")
}

internal fun video(width: Int, height: Int, hdr: String? = null) =
    """{"codec":"hevc","width":$width,"height":$height,"hdr":${hdr != null},"hdrFormat":${hdr?.let { "\"$it\"" }}}"""

internal fun stereo(language: String) =
    """{"codec":"aac","language":"$language","channels":2,"default":true,"group":"stereo"}"""

internal fun surround(language: String, channels: Int, atmos: Boolean = false) =
    """{"codec":"eac3","language":"$language","channels":$channels,"group":"surround","atmos":$atmos}"""

/**
 * Scales every animation's duration by [scale], read each frame: 0 finishes animations on their next frame, so
 * waiting for idle doesn't draw each of their frames on the CPU, and 1 plays them as the app does.
 */
internal class TestMotion(var scale: Float = 0f) : MotionDurationScale {
    override val scaleFactor: Float get() = scale
}

/** Hands every artwork request the same decoded picture, the way Coil's memory cache would on a warm app. */
internal fun useFakeArtwork() {
    val artwork = fakeArtwork()
    SingletonImageLoader.setUnsafe(
        ImageLoader.Builder(PlatformContext.INSTANCE).components {
            add(FakeArtworkFetcher.Factory(artwork))
        }.build(),
    )
}

private class FakeArtworkFetcher(private val image: CoilImage) : Fetcher {
    override suspend fun fetch() = ImageFetchResult(image, false, DataSource.MEMORY)

    class Factory(private val image: CoilImage) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader) = FakeArtworkFetcher(image)
    }
}

/** Colourful, busy artwork, so any of it that shows past a scrim stands out against the dark page. */
private fun fakeArtwork(width: Int = 1280, height: Int = 720): CoilImage {
    val surface = Surface.makeRasterN32Premul(width, height)
    val paint = Paint()
    for (y in 0 until height step 8) {
        for (x in 0 until width step 8) {
            paint.color = (0xFF shl 24) or ((x * 255 / width) shl 16) or ((y * 255 / height) shl 8) or
                ((x xor y) and 0xFF)
            surface.canvas.drawRect(Rect.makeXYWH(x.toFloat(), y.toFloat(), 8f, 8f), paint)
        }
    }
    val bitmap = Bitmap()
    bitmap.allocN32Pixels(width, height)
    surface.makeImageSnapshot().readPixels(bitmap, 0, 0)
    bitmap.setImmutable()
    return bitmap.asImage()
}

/** The title page's colours, read from its artwork, across the app and on two very different titles. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TitleThemeRenderTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private lateinit var platform: FakePlatform

    @BeforeTest
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-theme-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        platform = FakePlatform(mockApi())
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private val session get() = QuaySession(
        "Ada",
        "https://quay.test",
        store,
        OfflineFirstLibraryRepository(store.session.database),
    )

    @Test
    fun `a title page wears its own colours over Home's and only the bar follows the page on top`() {
        useArtworkByName()
        runBlocking { store.powerSync.execute("UPDATE titles SET backdrop = '/teal.jpg' WHERE id = '$SHOW'") }
        platform = FakePlatform(mockApi(heroBackdrops = true))
        val swipe = BackSwipe()
        runDesktopComposeUiTest(412, 915, testTimeout = 6.minutes) {
            setContent {
                WithBackInput(swipe) {
                    QuayTheme {
                        Surface {
                            val viewModel = remember { HomeViewModel(session.library) }
                            QuayApp(viewModel, session, platform, applyTheme = false)
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag(HERO_MORE_TAG).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(pillColor(HERO_WATCH_TAG).chroma() < GREY_CHROMA, "Home wears Quay's neutral scheme")
            val neutralBar = barColor()
            assertTrue(neutralBar.chroma() < GREY_CHROMA, "so does the bar: $neutralBar")

            // The first visit reads the title's colours from its artwork; the page and the bar take them on.
            onNodeWithTag(HERO_MORE_TAG).performClick()
            waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithTag(TITLE_WATCH_TAG).fetchSemanticsNodes().isNotEmpty() &&
                    pillColor(TITLE_WATCH_TAG).let { it.chroma() > TINTED_CHROMA && it.hueNear(TEAL) } &&
                    barColor().let { it.chroma() > TINTED_CHROMA && it.hueNear(TEAL) }
            }
            waitForIdle()
            val tealBar = barColor()
            captureScreenshot("title-theme-app-teal")

            // Halfway through a back swipe each page keeps its own colours; the bar sits between them.
            mainClock.autoAdvance = false
            swipe.start()
            swipe.move(0.5f)
            // The pages move the frame the fingers do; the bar recomposes in its new colours on the next.
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeByFrame()
            captureScreenshot("title-theme-back-swipe")
            assertTrue(pillColor(TITLE_WATCH_TAG).hueNear(TEAL), "the title keeps its colours under the fingers")
            assertTrue(pillColor(HERO_WATCH_TAG).chroma() < GREY_CHROMA, "Home keeps its own beneath it")
            assertBetween(neutralBar, tealBar, barColor(), "the bar follows the fingers")

            swipe.complete()
            mainClock.advanceTimeBy(SETTLE_MS)
            assertClose(neutralBar, barColor(), "back on Home, the bar settles on Quay's scheme")

            // Opened again, the title slides in already in its colours over Home's, and only the bar eases.
            onNodeWithTag(HERO_MORE_TAG).performClick()
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(FRAME_MS * 5)
            assertTrue(pillColor(TITLE_WATCH_TAG).hueNear(TEAL), "the title arrives in its own colours")
            assertTrue(pillColor(HERO_WATCH_TAG).chroma() < GREY_CHROMA, "Home keeps its own as it is covered")
            assertBetween(neutralBar, tealBar, barColor(), "the bar eases to the title's colours")
            mainClock.advanceTimeBy(SETTLE_MS)
            assertClose(tealBar, barColor(), "and settles on them")

            onNodeWithContentDescription("Back").performClick()
            mainClock.advanceTimeByFrame()
            mainClock.advanceTimeBy(FRAME_MS * 3)
            assertBetween(neutralBar, tealBar, barColor(), "going back, the bar eases back")
            mainClock.advanceTimeBy(SETTLE_MS)
            assertClose(neutralBar, barColor(), "to Quay's scheme")
            assertTrue(pillColor(HERO_WATCH_TAG).chroma() < GREY_CHROMA, "and Home never changed")
        }
    }

    @Test
    fun `two very different titles each wear their own scheme at phone and desktop widths`() {
        useArtworkByName()
        runBlocking {
            store.powerSync.execute("UPDATE titles SET backdrop = '/teal.jpg' WHERE id = '$SHOW'")
            store.powerSync.execute("UPDATE titles SET backdrop = '/ember.jpg' WHERE id = '$MOVIE'")
        }
        val titles = listOf(Triple("teal-show", SHOW, TEAL), Triple("ember-movie", MOVIE, EMBER))
        for ((name, id, seed) in titles) {
            for ((size, width, height) in listOf(Triple("phone", 412, 1100), Triple("desktop", 1280, 820))) {
                runDesktopComposeUiTest(width, height, testTimeout = 6.minutes) {
                    val themes = TitleThemes()
                    setContent {
                        QuayTheme {
                            CompositionLocalProvider(LocalTitleThemes provides themes) {
                                TitleTheme(themes.scheme(id)) {
                                    Surface {
                                        SharedTitleScreen(id, null, store, session.library, platform, {}, {})
                                    }
                                }
                            }
                        }
                    }
                    waitUntil(timeoutMillis = 15_000) { themes.has(id) }
                    waitUntil(timeoutMillis = 15_000) { pillColor(TITLE_WATCH_TAG).hueNear(seed) }
                    waitForIdle()
                    captureScreenshot("title-theme-$name-$size")
                }
            }
        }
    }

    /** The colour of the button tagged [tag], just inside its start edge or the window's, as drawn. */
    private fun ComposeUiTest.pillColor(tag: String): Color {
        val bounds = onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val pixels = onRoot().captureToImage().toPixelMap()
        return with(density) {
            pixels[maxOf(bounds.left + 6.dp, 6.dp).roundToPx(), ((bounds.top + bounds.bottom) / 2).roundToPx()]
        }
    }

    /** The bar's primary: the selected Home item's indicator, beside its icon above the label. */
    private fun ComposeUiTest.barColor(): Color {
        val label = onAllNodesWithText("Home", useUnmergedTree = true).fetchSemanticsNodes()
            .maxBy { it.boundsInRoot.top }.boundsInRoot
        val pixels = onRoot().captureToImage().toPixelMap()
        val beside = 20 * density.density
        return pixels[(label.center.x + beside).roundToInt(), (label.top - beside).roundToInt()]
    }

    private fun assertClose(expected: Color, actual: Color, message: String) =
        assertTrue(distance(expected, actual) <= 0.02f, "$message: expected $expected, got $actual")

    /** [actual] lies clearly between [from] and [to], neither one nor the other. */
    private fun assertBetween(from: Color, to: Color, actual: Color, message: String) = assertTrue(
        distance(from, actual) > 0.03f && distance(to, actual) > 0.03f &&
            distance(from, actual) < distance(from, to) && distance(to, actual) < distance(from, to),
        "$message: $actual is not between $from and $to",
    )

    private fun distance(a: Color, b: Color) = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

    private fun Color.chroma() = Hct.fromInt(toArgb()).chroma

    private fun Color.hueNear(seed: Color): Boolean {
        val d = abs(Hct.fromInt(toArgb()).hue - Hct.fromInt(seed.toArgb()).hue)
        return minOf(d, 360.0 - d) < 30.0
    }

    /** Serves artwork whose name says its colour ("/teal.jpg"), and the busy test pattern for anything else. */
    private fun useArtworkByName() {
        val pattern = fakeArtwork()
        val named = mapOf("teal" to fakeArtwork(TEAL), "ember" to fakeArtwork(EMBER))
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE).components {
                add(
                    Fetcher.Factory<Uri> { data, _, _ ->
                        val image = named.entries.firstOrNull { it.key in data.toString() }?.value ?: pattern
                        Fetcher { ImageFetchResult(image, false, DataSource.MEMORY) }
                    },
                )
            }.build(),
        )
    }
}

/** Artwork in one [color]: darker towards the bottom, a lighter glow at the top, as a real backdrop might be. */
private fun fakeArtwork(color: Color, width: Int = 1280, height: Int = 720): CoilImage {
    val surface = Surface.makeRasterN32Premul(width, height)
    val paint = Paint()
    for (y in 0 until height step 8) {
        val shade = 1f - 0.6f * y / height
        paint.color = Color(color.red * shade, color.green * shade, color.blue * shade).toArgb()
        surface.canvas.drawRect(Rect.makeXYWH(0f, y.toFloat(), width.toFloat(), 8f), paint)
    }
    paint.color = Color.White.copy(alpha = 0.25f).toArgb()
    surface.canvas.drawCircle(width * 0.7f, height * 0.25f, height * 0.2f, paint)
    val bitmap = Bitmap()
    bitmap.allocN32Pixels(width, height)
    surface.makeImageSnapshot().readPixels(bitmap, 0, 0)
    bitmap.setImmutable()
    return bitmap.asImage()
}

private val TEAL = Color(0xFF0F7C7A)

private const val FRAME_MS = 16L
private const val MIB = 1_048_576L
private const val SETTLE_MS = 2_000L
private val EMBER = Color(0xFFC4471A)

/** Below this HCT chroma a button reads as grey; above [TINTED_CHROMA] it wears a title's colour. */
private const val GREY_CHROMA = 6.0
private const val TINTED_CHROMA = 15.0

/** How far the trackpad stretches a list in the seam test: its end lands between two pixels. */
private const val STRETCH = 1.0031f

/** How much brighter than the page a scrimmed edge may get; artwork showing past the scrim adds 14 to 60. */
private const val RAW_ARTWORK_LIMIT = 4.5f

/** Stands in for the trackpad: a back swipe, step by step. */
private class BackSwipe : NavigationEventInput() {
    fun start() = dispatchOnBackStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))

    fun move(progress: Float) =
        dispatchOnBackProgressed(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = progress))

    fun complete() = dispatchOnBackCompleted()
}

@Composable
private fun WithBackInput(input: NavigationEventInput, content: @Composable () -> Unit) {
    val owner = rememberNavigationEventDispatcherOwner(parent = null)
    DisposableEffect(owner) {
        owner.navigationEventDispatcher.addInput(input)
        onDispose { owner.navigationEventDispatcher.removeInput(input) }
    }
    CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner, content = content)
}

/** The heroes' scrims at every density and sub-pixel offset: many full renders, so a class of its own. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class HeroScrimRenderTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private lateinit var platform: FakePlatform

    @BeforeTest
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-scrim-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        platform = FakePlatform(mockApi())
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private val session get() = QuaySession(
        "Ada",
        "https://quay.test",
        store,
        OfflineFirstLibraryRepository(store.session.database),
    )

    @Test
    fun `hero scrims cover their artwork to the last pixel wherever an edge falls between pixels`() {
        useFakeArtwork()
        runBlocking { store.powerSync.execute("UPDATE titles SET backdrop = '/backdrop.jpg'") }
        platform = FakePlatform(mockApi(heroBackdrops = true))
        val heroes = listOf(
            Triple(
                quay.ui.shared.screens.TITLE_HERO_TAG,
                "87%",
                @Composable {
                    SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
                },
            ),
            Triple(
                quay.ui.shared.screens.HOME_HERO_TAG,
                "More",
                @Composable {
                    val viewModel = remember { HomeViewModel(session.library) }
                    SharedHomeScreen(rememberHomeLibrary(viewModel), store, platform, onSelectTitle = {
                    }, onOpenCategory = { _, _ -> })
                },
            ),
        )
        // A page halfway through a swipe sits between pixels, and a stretched list ends between them.
        val transforms = listOf<Pair<String, GraphicsLayerScope.() -> Unit>>(
            "at rest" to {},
            "moved 0.3 px" to { translationX = 0.3f },
            "moved 0.5 px" to { translationX = 0.5f },
            "stretched" to {
                scaleY = STRETCH
                transformOrigin = TransformOrigin(0f, 0f)
            },
        )
        for ((tag, waitFor, screen) in heroes) {
            for (density in listOf(1f, 1.5f, 2f, 2.25f)) {
                for ((name, transform) in transforms) {
                    val edges = heroEdges(density, tag, waitFor, transform, screen)
                    assertTrue(
                        edges.left <= RAW_ARTWORK_LIMIT && edges.bottom <= RAW_ARTWORK_LIMIT,
                        "$tag $name at ${density}x: artwork shows past the scrim at the left edge " +
                            "(${edges.left}) or the bottom (${edges.bottom})",
                    )
                }
            }
        }
    }

    private class HeroEdges(val left: Float, val bottom: Float)

    /** How much brighter than the page the hero's left pixel column and its last pixel rows get, at most. */
    private fun heroEdges(
        density: Float,
        tag: String,
        waitFor: String,
        transform: GraphicsLayerScope.() -> Unit,
        screen: @Composable () -> Unit,
    ): HeroEdges {
        var edges: HeroEdges? = null
        runDesktopComposeUiTest((1100 * density).toInt(), (820 * density).toInt(), testTimeout = 6.minutes) {
            var background = Color.Unspecified
            // Frame by frame from the start: a free-running clock would play Home's ten-second backdrop drift and
            // its carousel frame after frame before the page counts as idle, which CI's CPU renderer can't afford.
            mainClock.autoAdvance = false
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(density)) {
                    QuayTheme {
                        background = MaterialTheme.colorScheme.background
                        Surface { Box(Modifier.graphicsLayer(transform)) { screen() } }
                    }
                }
            }
            waitUntil(timeoutMillis = 15_000) {
                mainClock.advanceTimeByFrame()
                onAllNodesWithText(waitFor, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            // The artwork arrives on its own time; measure only once it covers the middle of the hero.
            waitUntil(timeoutMillis = 15_000) {
                mainClock.advanceTimeByFrame()
                val hero = onNodeWithTag(tag).getUnclippedBoundsInRoot()
                val middle = onRoot().captureToImage().toPixelMap()[
                    ((hero.left + hero.right).value / 2 * density).toInt(),
                    ((hero.top.value + 120) * density).toInt(),
                ]
                abs(middle.red - background.red) + abs(middle.green - background.green) > 0.1f
            }
            repeat(5) { mainClock.advanceTimeByFrame() }
            val bounds = onNodeWithTag(tag).getUnclippedBoundsInRoot()
            val pixels = onRoot().captureToImage().toPixelMap()
            fun brightness(color: Color) = (color.red + color.green + color.blue) / 3f * 255f
            val page = brightness(background)
            fun excess(x: Int, y: Int) = brightness(pixels[x, y]) - page
            val left = (bounds.left.value * density).toInt()
            val right = (bounds.right.value * density).toInt() - 4
            val bottom = (bounds.bottom.value * density).toInt()
            val inside = (bounds.top.value * density).toInt() + 40 until bottom - 40
            edges = HeroEdges(
                left = inside.step(3).maxOf { excess(left, it) },
                bottom = (bottom - 1..(bottom * STRETCH).toInt() + 1).maxOf { y ->
                    (left + 4 until right step 3).maxOf { excess(it, y) }
                },
            )
        }
        return requireNotNull(edges)
    }
}

/** The shared screens driven by a TV remote: focus, OK and Back. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TvRemoteRenderTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private lateinit var platform: FakePlatform

    @BeforeTest
    fun setUp() = runBlocking {
        // Navigation 3's entry lifecycle owners assert they run on Main;
        // an unconfined Main makes the test thread count as Main.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-tv-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        platform = FakePlatform(mockApi())
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private val session get() = QuaySession(
        "Ada",
        "https://quay.test",
        store,
        OfflineFirstLibraryRepository(store.session.database),
    )

    @Test
    fun `a TV remote walks Home, opens a title with OK and Back returns to the card that opened it`() {
        val remote = TvRemote()
        var exits = 0
        render("home-tv", 960, 540, waitFor = "More", content = {
            TvRemoteScope(remote, onExit = { exits++ }) {
                val viewModel = remember { HomeViewModel(session.library) }
                QuayApp(viewModel, session, platform, applyTheme = false)
            }
        }) {
            // The hero's watch button has focus from the start, not the hero page or the rail.
            waitUntil(timeoutMillis = 5_000) { focusedLabel().startsWith("Continue watching") }
            press(Key.DirectionRight)
            assertEquals("More", focusedLabel())
            // Down leaves the hero for the rows below it.
            repeat(4) { if (!focusedLabel().startsWith("Test Movie")) press(Key.DirectionDown) }
            val card = focusedLabel()
            assertTrue(card.startsWith("Test Movie"), "a card in the first row has focus: $card")
            val cardBounds = focusedBounds()
            captureScreenshot("home-tv-card")

            press(Key.Enter)
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(TITLE_WATCH_TAG).fetchSemanticsNodes().isNotEmpty() }
            waitUntil(timeoutMillis = 5_000) { focusedLabel().isNotEmpty() && focusedBounds() != cardBounds }
            captureScreenshot("title-tv")

            runOnIdle { remote.back() }
            waitForIdle()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(TITLE_WATCH_TAG).fetchSemanticsNodes().isEmpty() }
            waitUntil(timeoutMillis = 5_000) { focusedLabel() == card }
            assertEquals(cardBounds, focusedBounds(), "Back gives focus to the card that opened the title")
            assertEquals(0, exits)

            // On Home itself Back leads to its top, then to the rail. From there it leaves the app.
            for (place in listOf("Continue watching", "Home")) {
                runOnIdle { remote.back() }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { focusedLabel().startsWith(place) }
                assertEquals(0, exits)
            }
            runOnIdle { remote.back() }
            waitForIdle()
            assertEquals(1, exits)
        }
    }

    @Test
    fun `a title on a TV shows its picture and sound quality`() {
        useFakeArtwork()
        runBlocking {
            store.powerSync.execute("UPDATE titles SET backdrop = '/backdrop.jpg'")
            store.setMedia(MOVIE_VIDEO, video(3840, 1600, "hdr10"), stereo("eng"), surround("eng", 6, atmos = true))
        }
        render("badges-movie-tv", 960, 540, waitFor = "87%", content = {
            TvRemoteScope(TvRemote(), onExit = {}) {
                SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
            }
        }) {
            for (badge in listOf("4K Ultra HD video", "High dynamic range video", "Dolby Atmos sound")) {
                onNodeWithContentDescription(badge).assertIsDisplayed()
            }
        }
    }

    @Test
    fun `Back on a TV returns from another tab to Home before it leaves the app`() {
        val remote = TvRemote()
        var exits = 0
        render("search-tv", 960, 540, waitFor = "More", content = {
            TvRemoteScope(remote, onExit = { exits++ }) {
                val viewModel = remember { HomeViewModel(session.library) }
                QuayApp(viewModel, session, platform, applyTheme = false)
            }
        }) {
            waitUntil(timeoutMillis = 5_000) { focusedLabel().startsWith("Continue watching") }
            // Left from the hero reaches the rail on the open page, and up and down move along it.
            press(Key.DirectionLeft)
            assertEquals("Home", focusedLabel())
            press(Key.DirectionDown)
            assertEquals("Search", focusedLabel())
            press(Key.Enter)
            waitForIdle()
            assertTrue(onNodeWithText("Search").fetchSemanticsNode().config.contains(SemanticsProperties.Selected))
            runOnIdle { remote.back() }
            waitForIdle()
            assertEquals(0, exits, "Back on Search goes to Home, not out of the app")
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("More").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** The text, or else the description, of what has focus; empty when nothing has. */
    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
        val description = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
        return text ?: description ?: ""
    }

    private fun ComposeUiTest.focusedBounds() =
        onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    // Linux CI renders on the CPU and needs more than a minute; build.gradle.kts raises the outer runTest too.
    // Every wait for idle steps the clock one frame at a time through running animations, drawing each frame,
    // blur and all, on the CPU: the hero's 10-second backdrop zoom alone cost about 625 frames per wait.
    // TestMotion ends animations on their next frame, as Android's animator duration scale of 0 does.
    private fun render(
        name: String,
        width: Int,
        height: Int,
        waitFor: String,
        content: @Composable () -> Unit,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width, height, effectContext = TestMotion(), testTimeout = 6.minutes) {
        setContent { QuayTheme { Surface(content = content) } }
        try {
            waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithText(waitFor, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
        } finally {
            captureScreenshot(name)
        }
        checks()
    }
}
