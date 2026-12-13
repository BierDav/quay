package quay.ui.shared

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.powersync.DatabaseDriverFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.api.QuayApiClient
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.SharedAccountScreen
import quay.ui.shared.screens.SharedDownloadsScreen
import quay.ui.shared.screens.SharedSearchScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.shared.screens.SharedTitleScreen
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PROFILE = "01950000-0000-7000-8000-0000000000aa"
private const val SHOW = "01950000-0000-7000-8000-000000000101"
private const val MOVIE = "01950000-0000-7000-8000-000000000201"
private const val MOVIE_VIDEO = "01950000-0000-7000-8000-000000000202"
private const val SEASON = "01950000-0000-7000-8000-000000000111"
private const val TS = "2026-12-13 04:00:00+00"

private fun episodeId(n: Int) = "01950000-0000-7000-8000-00000000012$n"
private fun episodeVideo(n: Int) = "01950000-0000-7000-8000-00000000013$n"

/** Records every platform call the shared screens make, so tests can assert behavior without a device. */
private class FakePlatform(api: QuayApiClient) : QuayPlatformBridge {
    private val client = api
    override val downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    override val downloadSpeedBytesPerSec = MutableStateFlow<Map<String, Long>>(emptyMap())
    override val pauseOnMetered = MutableStateFlow(true)
    val tracked = mutableSetOf<String>()
    val enqueued = mutableListOf<Pair<String, String>>()
    val played = mutableListOf<PlaybackRequest>()
    val opened = mutableListOf<String>()

    override fun setPauseOnMetered(enabled: Boolean) {
        pauseOnMetered.value = enabled
    }

    override fun isSeriesTracked(titleId: String) = titleId in tracked
    override fun setSeriesTracked(titleId: String, tracked: Boolean) {
        if (tracked) this.tracked += titleId else this.tracked -= titleId
    }

    override fun listDownloadedVideoIds() = downloadProgress.value.filterValues { it >= 1f }.keys.toList()
    override fun downloadedSizeBytes(videoId: String) = 1_610_612_736L
    override fun refreshCompletedDownloads(videoIds: List<String>) = Unit
    override fun enqueueDownload(videoId: String, label: String) {
        enqueued += videoId to label
        downloadProgress.update { it + (videoId to 0.4f) }
    }

    override fun removeDownload(videoId: String) {
        downloadProgress.update { it - videoId }
    }

    override fun play(request: PlaybackRequest) {
        played += request
    }

    override fun openExternalUrl(url: String) {
        opened += url
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = block(client)
}

private fun mockApi(): QuayApiClient {
    val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    val catalog = """
        {"items":[
          {"tmdbId":1,"kind":"show","name":"Catalog Show","originalTitle":"Catalog Show","overview":"","voteAverage":7.5,"year":2024},
          {"tmdbId":2,"kind":"movie","name":"Catalog Movie","originalTitle":"Catalog Movie","overview":"","voteAverage":6.1,"year":2023}
        ]}
    """.trimIndent()
    // Answer inline on the caller's thread so responses resume under the UI test's virtual clock.
    val engine = MockEngine.create {
        dispatcher = Dispatchers.Unconfined
        addHandler { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/v1/me/watch-sync") -> respond("""{"linked":false}""", HttpStatusCode.OK, json)
                path.endsWith("/sync-seasons") -> respond("{}", HttpStatusCode.OK, json)
                path.contains("/v1/catalog/") -> respond(catalog, HttpStatusCode.OK, json)
                path.contains("/v1/preferences/") -> respond("{}", HttpStatusCode.OK, json)
                else -> respond("{}", HttpStatusCode.NotFound, json)
            }
        }
    }
    return QuayApiClient("https://quay.test", { "token" }, engine)
}

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class SharedScreensRenderTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private lateinit var platform: FakePlatform
    private val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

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
    fun `phone and desktop shells render the same shared home`() {
        for ((name, size) in listOf("phone" to (412 to 1400), "desktop" to (1280 to 1000))) {
            render("home-$name", size.first, size.second, waitFor = "Because you watched Test Show", content = {
                val viewModel = remember { HomeViewModel(session.library) }
                if (name == "phone") {
                    QuayApp(viewModel, session, platform, onSignOut = {}, applyTheme = false)
                } else {
                    QuayApp(viewModel, session, platform, onSignOut = {}, applyTheme = false, railWidth = 92.dp)
                }
            }) {
                expect("Continue watching", "S1 E2 · Second", "Trending now", "Your library", "Search", "Downloads")
            }
        }
    }

    @Test
    fun `title screen resumes at the next episode and starts the smart download window`() {
        render("title-show", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            expect("Continue watching", "S01E02", "7 episodes", "Important information")
            onNodeWithContentDescription("Download").performClick()
            waitForIdle()
        }
        assertTrue(SHOW in platform.tracked, "downloading a show turns on smart downloads")
        // Episode 1 is watched, so the five-episode window starts at the resume point.
        assertEquals((2..6).map(::episodeVideo), platform.enqueued.map { it.first })
        assertEquals("Test Show S1E2", platform.enqueued.first().second)
    }

    @Test
    fun `playing an episode of a tracked show rotates the download window`() {
        platform.tracked += SHOW
        platform.downloadProgress.value = mapOf(episodeVideo(1) to 1f, episodeVideo(2) to 1f)
        render("title-show-play", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            onAllNodesWithText("Continue watching")[0].performClick()
            waitForIdle()
        }
        assertEquals(episodeVideo(2), platform.played.single().videoId)
        assertTrue(episodeVideo(1) !in platform.downloadProgress.value, "episodes before the resume point are removed")
        assertEquals((3..6).map(::episodeVideo), platform.enqueued.map { it.first })
    }

    @Test
    fun `playing with a full download window queues nothing extra`() {
        platform.tracked += SHOW
        platform.downloadProgress.value = (2..6).associate { episodeVideo(it) to 1f }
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
    fun `a tracked show with nothing on disk can turn smart downloads off`() {
        platform.tracked += SHOW
        render("title-show-tracked", 412, 1700, waitFor = "Season 1", content = {
            SharedTitleScreen(SHOW, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            expect("Downloads on")
            onNodeWithContentDescription("Downloads on").performClick()
            waitForIdle()
            expect("Download")
        }
        assertTrue(SHOW !in platform.tracked)
        assertEquals(emptyList(), platform.enqueued)
    }

    @Test
    fun `movie title screen offers download and trailer`() {
        render("title-movie", 412, 1300, waitFor = "Test Movie", content = {
            SharedTitleScreen(MOVIE, null, store, session.library, platform, onOpenTitle = {}, onBack = {})
        }) {
            expect("Continue watching", "Watchlisted", "Trailer")
            onNodeWithContentDescription("Download").performClick()
            onAllNodesWithText("Trailer")[0].performClick()
            waitForIdle()
        }
        assertEquals(listOf(MOVIE_VIDEO to "Test Movie"), platform.enqueued)
        assertEquals(
            "https://www.youtube.com/results?search_query=Test%20Movie%202023%20trailer",
            platform.opened.single(),
        )
    }

    @Test
    fun `account screen offers watch sync and metered downloads`() {
        render("account", 412, 1400, waitFor = "Link account", content = {
            SharedAccountScreen(session, platform, onSignOut = {})
        }) {
            expect("Ada", "https://quay.test", "Pause downloads on metered networks", "SerienStream (s.to)", "Sign out")
            onNode(isToggleable()).performClick()
            waitForIdle()
        }
        assertEquals(false, platform.pauseOnMetered.value)
    }

    @Test
    fun `downloads screen lists active and finished downloads`() {
        platform.downloadProgress.value = mapOf(MOVIE_VIDEO to 1f, episodeVideo(3) to 0.5f)
        platform.downloadSpeedBytesPerSec.value = mapOf(episodeVideo(3) to 3_145_728L)
        render("downloads", 412, 915, waitFor = "Test Movie", content = {
            SharedDownloadsScreen(store, platform, onOpenTitle = {})
        }) {
            expect("Downloading", "Downloaded", "S1 E3 · Third", "50% • 3.0 MB/s", "1.5 GB")
        }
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

    private fun render(
        name: String,
        width: Int,
        height: Int,
        waitFor: String,
        content: @Composable () -> Unit,
        checks: ComposeUiTest.() -> Unit,
    ) = runDesktopComposeUiTest(width, height) {
        setContent { QuayTheme { Surface(content = content) } }
        try {
            waitUntil(timeoutMillis = 15_000) {
                onAllNodesWithText(waitFor, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
        } finally {
            val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                .encodeToData(EncodedImageFormat.PNG)
            File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
        }
        checks()
    }

    private fun ComposeUiTest.expect(vararg texts: String) {
        for (text in texts) {
            assertTrue(
                onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                "expected \"$text\" on screen",
            )
        }
    }
}

private suspend fun seed(store: ProfileSyncStore) {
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
