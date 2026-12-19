package quay.desktop.player

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.ui.player.FullscreenTransition
import quay.ui.player.PlayerBackend
import quay.ui.player.PlayerScreen
import quay.ui.player.PlayerStream
import quay.ui.player.PlayerWindow
import quay.ui.player.PointerActivity
import quay.ui.shared.PlaybackRequest
import java.io.File
import java.io.IOException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import quay.api.generated.models.IntroInterval as IntroRequest

/** A stream that fails never closes the player: it says why under the play button and tries again for as long. */
@OptIn(ExperimentalTestApi::class)
class PlayerRetryTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-retry").toFile()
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
    fun `a server that can't be reached is tried again and again, with the player left open`() =
        runDesktopComposeUiTest {
            val backend = UnreachableBackend()
            var closes = 0
            setContent {
                PlayerScreen(
                    request = ARRIVAL,
                    store = store,
                    backend = backend,
                    hostScope = scope,
                    window = StillWindow,
                    close = { closes++ },
                )
            }
            waitUntil("the error card shows", TIMEOUT_MS) {
                onAllNodesWithText("Can't reach the server").fetchSemanticsNodes().isNotEmpty()
            }
            // Tried again after each pause (their lengths are PlaybackRecoveryTest's), never giving up.
            mainClock.advanceTimeBy(15_000)
            waitUntil("it kept trying", TIMEOUT_MS) { backend.opens.size >= 5 }
            onNodeWithText("Can't reach the server").assertExists()
            assertTrue(
                onAllNodesWithText("Trying again", substring = true).fetchSemanticsNodes().isNotEmpty(),
                "it says when it tries again",
            )

            // Try now doesn't wait for the next scheduled attempt.
            val before = backend.opens.size
            onNodeWithText("Try now").performClick()
            waitUntil("Try now tried at once", 2_000) { backend.opens.size > before }

            assertEquals(0, closes, "the player never closed itself")
        }

    /** Its server can't be reached: every open fails the way the apps' playback call does offline. */
    private class UnreachableBackend : PlayerBackend {
        val opens: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override suspend fun open(videoId: String): PlayerStream {
            opens += videoId
            throw IOException("Could not start playback.", UnknownHostException("quay.test"))
        }

        override suspend fun setIntro(videoId: String, interval: IntroRequest?) = Unit
    }

    private object StillWindow : PlayerWindow {
        override val isFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun hideCursorUntilMouseMoves() = Unit
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        val ARRIVAL = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
