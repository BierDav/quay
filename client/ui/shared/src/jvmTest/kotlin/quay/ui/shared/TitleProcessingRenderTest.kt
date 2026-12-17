package quay.ui.shared

import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import coil3.SingletonImageLoader
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import quay.data.model.ProfileId
import quay.data.repository.OfflineFirstLibraryRepository
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.shared.screens.PROCESSING_TAG
import quay.ui.shared.screens.SharedTitleScreen
import quay.ui.theme.QuayTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Videos on their way to Quay, live on a show's episodes and a film's page until they play. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TitleProcessingRenderTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore
    private val platform = FakePlatform(mockApi())
    private val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

    @BeforeTest
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        dbDir = Files.createTempDirectory("quay-processing-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId(PROFILE),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
        seed(store)
        useFakeArtwork()
        sql("UPDATE titles SET backdrop = '/backdrop.jpg'")
    }

    @AfterTest
    fun tearDown() = runBlocking {
        SingletonImageLoader.reset()
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun sql(statement: String) {
        runBlocking { store.powerSync.execute(statement) }
    }

    /** Takes [videoId] of [episodeId] (null: the film) off the playable videos and puts it on its way, as [state]. */
    private fun onItsWay(videoId: String, titleId: String, episodeId: String?, state: String, progress: Double?) {
        sql("DELETE FROM videos WHERE id = '$videoId'")
        val episode = episodeId?.let { "'$it'" } ?: "NULL"
        sql(
            """
            INSERT INTO video_processing (id, title_id, episode_id, state, stage, progress, created_at, updated_at)
            VALUES ('$videoId', '$titleId', $episode, '$state', NULL, ${progress ?: "NULL"}, '$TS', '$TS')
            """.trimIndent(),
        )
    }

    @Test
    fun `an episode shows its upload, then packaging, live until it plays`() {
        onItsWay(episodeVideo(6), SHOW, episodeId(6), "failed", null)
        onItsWay(episodeVideo(7), SHOW, episodeId(7), "uploading", 0.43)
        render(1920, 1300) {
            waitForText("Uploading · 43%")
            expect("Processing failed")
            capture("processing-episodes-uploading")

            sql("UPDATE video_processing SET state = 'queued', progress = NULL WHERE id = '${episodeVideo(7)}'")
            waitForText("Waiting to process")

            sql(
                "UPDATE video_processing SET state = 'packaging', stage = 'encoding', progress = 0.61 " +
                    "WHERE id = '${episodeVideo(7)}'",
            )
            waitForText("Processing · Encoding 61%")
            capture("processing-episodes-encoding")

            // Ready: the row goes and the playable video arrives, as PowerSync replicates both.
            sql("DELETE FROM video_processing WHERE id = '${episodeVideo(7)}'")
            sql(
                """
                INSERT INTO videos (id, title_id, episode_id, state, size_bytes, duration_seconds, video, audio,
                    subtitles, created_at, updated_at)
                VALUES ('${episodeVideo(7)}', '$SHOW', '${episodeId(7)}', 'ready', 1, 3000, NULL, '[]', '[]',
                    '$TS', '$TS')
                """.trimIndent(),
            )
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(PROCESSING_TAG).fetchSemanticsNodes().size == 1 }
            assertTrue(onAllNodesWithText("Processing · Encoding", substring = true).fetchSemanticsNodes().isEmpty())
            // Only the failed episode is still unplayable, and it says why rather than "Unavailable".
            assertTrue(onAllNodesWithText("Unavailable", substring = true).fetchSemanticsNodes().isEmpty())
            capture("processing-episodes-ready")
        }
    }

    @Test
    fun `a film's page shows its processing in place of Watch now, and a failure`() {
        onItsWay(MOVIE_VIDEO, MOVIE, null, "packaging", null)
        sql("UPDATE video_processing SET stage = 'publishing', progress = 0.25")
        render(412, 1000, titleId = MOVIE) {
            waitForText("Storing 25%")
            expect("Processing")
            assertTrue(onAllNodesWithText("Continue watching").fetchSemanticsNodes().isEmpty())
            assertTrue(onAllNodesWithText("No video is available yet.").fetchSemanticsNodes().isEmpty())
            assertEquals(1, onAllNodesWithTag(PROCESSING_TAG).fetchSemanticsNodes().size)
            capture("processing-movie-storing")

            sql("UPDATE video_processing SET state = 'uploading', stage = NULL, progress = 0.9")
            waitForText("90%")
            expect("Uploading")

            sql("UPDATE video_processing SET state = 'failed', progress = NULL")
            waitForText("Processing failed")
            expect("Send the file to Quay again to try once more.")
            capture("processing-movie-failed")
        }
        render(1280, 820, titleId = MOVIE) {
            waitForText("Processing failed")
            capture("processing-movie-failed-desktop")

            sql("DELETE FROM video_processing")
            sql(
                """
                INSERT INTO videos (id, title_id, episode_id, state, size_bytes, duration_seconds, video, audio,
                    subtitles, created_at, updated_at)
                VALUES ('$MOVIE_VIDEO', '$MOVIE', NULL, 'ready', 1, 6000, NULL, '[]', '[]', '$TS', '$TS')
                """.trimIndent(),
            )
            waitForText("Continue watching")
            assertTrue(onAllNodesWithTag(PROCESSING_TAG).fetchSemanticsNodes().isEmpty())
        }
    }

    private fun render(width: Int, height: Int, titleId: String = SHOW, checks: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width, height, testTimeout = 6.minutes) {
            val library = OfflineFirstLibraryRepository(store.session.database)
            setContent {
                QuayTheme {
                    Surface {
                        SharedTitleScreen(titleId, null, store, library, platform, onOpenTitle = {}, onBack = {})
                    }
                }
            }
            checks()
        }

    private fun ComposeUiTest.waitForText(text: String) {
        waitUntil(timeoutMillis = 15_000) {
            onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.expect(vararg texts: String) {
        for (text in texts) {
            assertTrue(
                onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                "expected \"$text\" on screen",
            )
        }
    }

    private fun ComposeUiTest.capture(name: String) {
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
            .encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
    }
}
