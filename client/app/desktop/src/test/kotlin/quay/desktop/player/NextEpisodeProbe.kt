package quay.desktop.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assume.assumeTrue
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.player.FullscreenTransition
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerSession
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.NEXT_EPISODE_TAG
import quay.ui.shared.PlaybackRequest
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import quay.api.generated.models.IntroInterval as IntroRequest

/**
 * The next episode on the Mac's real player, skipped unless `QUAY_PLAYER_PROBE` names a folder with two short videos,
 * `ep1.mp4` and `ep2.mp4` (20 s each will do):
 *
 *     QUAY_PLAYER_PROBE=/tmp/quay-probe ./gradlew :app:desktop:test --tests '*NextEpisodeProbe' --rerun
 *
 * The first episode plays from 3 s with its outro at 8 s: the next episode loads ahead, its button shows in the
 * credits and counts down, and the second episode then plays on the very player that loaded it, without opening its
 * stream again. A screenshot of the button lands in the folder.
 */
@OptIn(ExperimentalTestApi::class)
class NextEpisodeProbe {
    @Test
    fun `the next episode loads ahead, counts down in the credits and plays on the player that loaded it`() {
        val folder = System.getenv("QUAY_PLAYER_PROBE")
        assumeTrue("QUAY_PLAYER_PROBE is not set", !folder.isNullOrBlank())
        val dbDir = Files.createTempDirectory("quay-next-episode").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = runBlocking {
            ProfileSyncStore.openLocal(
                ProfileId("p-1"),
                DatabaseDriverFactory(),
                scope,
                ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
            )
        }
        try {
            seed(store)
            probe(store, scope, File(folder))
        } finally {
            runBlocking { store.close() }
            scope.cancel()
            dbDir.deleteRecursively()
        }
    }

    private fun probe(store: ProfileSyncStore, hostScope: CoroutineScope, folder: File) = runDesktopComposeUiTest(
        1280,
        720,
    ) {
        val backend = FileBackend(folder)
        val sessions = Collections.synchronizedList(mutableListOf<PlayerSession>())
        sessionsNow = { sessions.toList() }
        var request by mutableStateOf(EPISODE_1)
        setContent {
            key(request.titleId) {
                PlayerScreen(
                    request = request,
                    store = store,
                    backend = backend,
                    hostScope = hostScope,
                    window = StillWindow,
                    close = {},
                    playNext = { request = it },
                    extras = { session ->
                        if (sessions.lastOrNull() !== session) sessions += session
                        PlayerExtras.None
                    },
                )
            }
        }
        // The clock follows the real one frame by frame, as the app's does; looking at the tree must not run it ahead.
        mainClock.autoAdvance = false
        await("the next episode loads ahead of the credits", PLAY_TIMEOUT) { VIDEO_2 in backend.opened }
        await("the button shows in the credits", PLAY_TIMEOUT) {
            onAllNodesWithTag(NEXT_EPISODE_TAG).fetchSemanticsNodes().isNotEmpty() || request.videoId == VIDEO_2
        }
        assertEquals(VIDEO_1, request.videoId, "the button showed before the next episode started")
        val shown = System.nanoTime()
        val shownClock = mainClock.currentTime
        val first = sessions.first()
        println("probe: credits at ${first.positionMs} ms")
        await("halfway through the countdown", PLAY_TIMEOUT) { mainClock.currentTime - shownClock >= HALFWAY_MS }
        save(onRoot().captureToImage().asSkiaBitmap().let(Image::makeFromBitmap), File(folder, "next-episode.png"))

        await("the countdown moved on to the next episode", PLAY_TIMEOUT) { request.videoId == VIDEO_2 }
        val countdownMs = (System.nanoTime() - shown) / 1_000_000
        println("probe: counted down for $countdownMs ms (${mainClock.currentTime - shownClock} ms on the test clock)")
        assertTrue(countdownMs in 4_000..7_000, "a five second countdown: $countdownMs ms")
        val switched = System.nanoTime()
        await("the second episode plays", PLAY_TIMEOUT) {
            sessions.size == 2 && sessions[1].status.playing && sessions[1].positionMs > 0
        }
        val startMs = (System.nanoTime() - switched) / 1_000_000
        println("probe: the second episode played $startMs ms after the switch, at ${sessions[1].positionMs} ms")
        assertEquals(1, backend.opened.count { it == VIDEO_2 }, "its stream opened once, ahead: ${backend.opened}")
        assertTrue(startMs < 1_500, "it started at once: $startMs ms")
    }

    private fun androidx.compose.ui.test.ComposeUiTest.await(what: String, timeout: Long, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeout
        var said = 0L
        while (!check()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting until $what")
            if (System.currentTimeMillis() - said > 1_000) {
                said = System.currentTimeMillis()
                println("probe: waiting until $what; ${sessionsNow().joinToString { "${it.status}" }}")
            }
            mainClock.advanceTimeByFrame()
            Thread.sleep(FRAME_MS)
        }
        println("probe: $what")
    }

    private var sessionsNow: () -> List<PlayerSession> = { emptyList() }

    private fun save(image: Image, file: File) {
        image.encodeToData(EncodedImageFormat.PNG)?.bytes?.let(file::writeBytes)
        println("probe: saved ${file.absolutePath}")
    }

    private fun seed(store: ProfileSyncStore) = runBlocking {
        val db = store.powerSync
        db.execute(
            "INSERT INTO seasons (id, title_id, number, name, overview, poster, air_date, created_at, updated_at) " +
                "VALUES ('$SEASON', '$SHOW', 1, '$SEASON_NAME', '{}', NULL, NULL, '$TS', '$TS')",
        )
        for ((episode, number) in listOf(EPISODE_1.episodeId!! to 1, EPISODE_2_ID to 2)) {
            db.execute(
                "INSERT INTO episodes (id, season_id, title_id, number, name, overview, still, air_date, " +
                    "runtime_minutes, created_at, updated_at) VALUES ('$episode', '$SEASON', '$SHOW', $number, " +
                    "'${episodeName(number)}', '{}', NULL, NULL, 1, '$TS', '$TS')",
            )
        }
        for ((video, episode) in listOf(VIDEO_1 to EPISODE_1.episodeId, VIDEO_2 to EPISODE_2_ID)) {
            db.execute(
                "INSERT INTO videos (id, title_id, episode_id, state, size_bytes, duration_seconds, video, audio, " +
                    "subtitles, created_at, updated_at) VALUES ('$video', '$SHOW', '$episode', 'ready', 1, 20, " +
                    "NULL, '[]', '[]', '$TS', '$TS')",
            )
        }
        db.execute(
            "INSERT INTO markers (id, video_id, kind, start_seconds, end_seconds, source, created_at, updated_at) " +
                "VALUES ('m-1', '$VIDEO_1', 'outro', 8, 20, 'skipdb', '$TS', '$TS')",
        )
    }

    /** Plays the folder's `ep1.mp4` and `ep2.mp4` for the two episodes' videos. */
    private class FileBackend(private val folder: File) : PlayerBackend {
        val opened: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override suspend fun open(videoId: String): PlayerStream {
            opened += videoId
            val file = File(folder, if (videoId == VIDEO_1) "ep1.mp4" else "ep2.mp4")
            return PlayerStream(file.toURI().toString())
        }

        override suspend fun setIntro(videoId: String, interval: IntroRequest?) = Unit
    }

    private object StillWindow : PlayerWindow {
        override val isFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()
        override fun setFullscreen(fullscreen: Boolean) = Unit
        override fun setTitleBar(size: DpSize?) = Unit
        override fun hideCursorUntilMouseMoves() = Unit
    }

    private companion object {
        const val TS = "2026-12-18T12:00:00Z"
        const val SEASON_NAME = """{"en":"Season 1"}"""

        fun episodeName(number: Int) = """{"en":"Episode $number"}"""
        const val SHOW = "0195a000-0000-7000-8000-0000000000a1"
        const val SEASON = "0195a000-0000-7000-8000-0000000000b1"
        const val EPISODE_2_ID = "0195a000-0000-7000-8000-0000000000c2"
        const val VIDEO_1 = "0195a000-0000-7000-8000-0000000000d1"
        const val VIDEO_2 = "0195a000-0000-7000-8000-0000000000d2"
        const val PLAY_TIMEOUT = 30_000L
        const val FRAME_MS = 16L
        const val HALFWAY_MS = 2_500L
        val EPISODE_1 = PlaybackRequest(
            titleId = SHOW,
            episodeId = "0195a000-0000-7000-8000-0000000000c1",
            videoId = VIDEO_1,
            title = "Probe",
            subtitle = "S01E01 · Episode 1",
            startPositionSeconds = 3.0,
        )
    }
}
