package quay.desktop.player

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpSize
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.player.FullscreenTransition
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerElsewhere
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.PlaybackRequest
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import quay.api.generated.models.IntroInterval as IntroRequest

/** The player while its video plays elsewhere (picture in picture, a TV): the window is the app's, the session goes on. */
@OptIn(ExperimentalTestApi::class)
class PlayerAwayTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-away").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = ProfileSyncStore.openLocal(
            ProfileId("p-1"),
            DatabaseDriverFactory(),
            scope,
            ProfileSyncStoreOptions(dbDirectory = dbDir.absolutePath),
        )
    }

    @AfterTest
    fun tearDown() = runBlocking<Unit> {
        store.close()
        scope.cancel()
        dbDir.deleteRecursively()
    }

    @Test
    fun `away, the player leaves the window to the app and its own shape, and comes back to the same session`() =
        runDesktopComposeUiTest {
            val backend = StalledBackend()
            val window = RecordingWindow()
            val extras = AwayExtras()
            var sessions = 0
            var ended = 0
            setContent {
                PlayerScreen(
                    request = ARRIVAL,
                    store = store,
                    backend = backend,
                    hostScope = scope,
                    window = window,
                    close = {},
                    modifier = Modifier.testTag(PLAYER),
                    extras = { session ->
                        DisposableEffect(session) {
                            sessions++
                            onDispose { ended++ }
                        }
                        extras
                    },
                )
            }
            waitForIdle()
            assertEquals(1, onAllNodesWithTag(PLAYER).fetchSemanticsNodes().size, "the player shows")

            extras.away = true
            waitForIdle()
            assertTrue(onAllNodesWithTag(PLAYER).fetchSemanticsNodes().isEmpty(), "nothing of the player in the window")
            assertTrue(window.titleBars.lastOrNull() == null && window.titleBars.isNotEmpty(), "its own title bar back")
            assertTrue(window.movieModeLeft > 0, "the window out of movie mode")

            extras.away = false
            waitForIdle()
            assertEquals(1, onAllNodesWithTag(PLAYER).fetchSemanticsNodes().size, "the player is back")
            assertEquals(1 to 0, sessions to ended, "the same session throughout, never closed")
            assertEquals(1, backend.opened.size, "the video opened once")
        }

    private class AwayExtras : PlayerExtras {
        override var away by mutableStateOf(false)
        override val elsewhere: PlayerElsewhere? get() = null
    }

    /** Opens nothing: the stream never comes, so the session stays loading for as long as the test runs. */
    private class StalledBackend : PlayerBackend {
        val opened: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override suspend fun open(videoId: String): PlayerStream {
            opened += videoId
            awaitCancellation()
        }

        override suspend fun setIntro(videoId: String, interval: IntroRequest?) = Unit
    }

    private class RecordingWindow : PlayerWindow {
        val titleBars: MutableList<DpSize?> = Collections.synchronizedList(mutableListOf())
        var movieModeLeft = 0
        override val isFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun setTitleBar(size: DpSize?) {
            titleBars += size
        }

        override fun hideCursorUntilMouseMoves() = Unit

        override fun exitMovieMode() {
            movieModeLeft++
        }
    }

    private companion object {
        const val PLAYER = "player"
        val ARRIVAL = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
