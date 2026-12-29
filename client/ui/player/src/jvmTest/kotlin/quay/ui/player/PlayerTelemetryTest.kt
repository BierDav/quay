package quay.ui.player

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.powersync.DatabaseDriverFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import quay.api.generated.models.ClientTelemetry
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import quay.telemetry.Telemetry
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryAnswer
import quay.telemetry.TelemetryApp
import quay.telemetry.TelemetrySetup
import quay.telemetry.TelemetrySink
import quay.telemetry.TelemetryStore
import quay.telemetry.Usage
import quay.ui.shared.PlaybackRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** What the player reports of its waits, on a [FakePlayer]. */
@OptIn(ExperimentalTestApi::class)
class PlayerTelemetryTest {
    private lateinit var dbDir: File
    private lateinit var scope: CoroutineScope
    private lateinit var store: ProfileSyncStore

    @BeforeTest
    fun setUp() = runBlocking<Unit> {
        dbDir = Files.createTempDirectory("quay-player-telemetry").toFile()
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
    fun `the start, a stall and a wait after a seek are reported`() {
        val reports = RecordedTelemetry()
        Telemetry.use(reports)
        try {
            runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
                lateinit var session: PlayerSession
                val fake = showPlayer { session = it }
                fake.session.ready(DURATION_MS)
                idle(1_000L)
                assertEquals(listOf("playback.startup"), reports.metrics.map { it.first })

                // The meter runs on real time, as in the app; anything shorter would not count.
                fun wait() {
                    fake.session.buffering(true)
                    idle(TICK_MS)
                    Thread.sleep(300L)
                    fake.session.buffering(false)
                    idle(1_000L)
                }
                wait()
                runOnIdle { session.seekTo(60_000L) }
                wait()
            }
        } finally {
            Telemetry.use(null)
        }
        val (startup, stall, seek) = reports.metrics.map { it.second }
        assertEquals("played", startup["outcome"])
        assertEquals(REQUEST.videoId, startup["video.id"])
        assertEquals("rebuffer", stall["cause"])
        assertEquals("seek", seek["cause"])
        assertEquals(3, reports.metrics.size)
    }

    @Test
    fun `a viewing and what the user did in it are reported`() {
        val reports = RecordedTelemetry()
        val follows = scope.launch { collectUsage(reports) }
        try {
            runDesktopComposeUiTest(WIDTH, HEIGHT, testTimeout = 6.minutes) {
                waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { Usage.offered.value }
                lateinit var session: PlayerSession
                val fake = showPlayer { session = it }
                fake.session.ready(DURATION_MS)
                idle(1_000L)
                runOnIdle {
                    session.togglePlay()
                    session.togglePlay()
                    session.speed = 1.5f
                }
                onRoot().performKeyInput { pressKey(Key.DirectionRight) }
                idle(3_000L)
                // Leaving the app pauses too, which nobody pressed.
                runOnIdle {
                    session.pause()
                    session.close()
                }
            }
        } finally {
            follows.cancel()
            Telemetry.use(null)
        }
        val did = reports.metrics.filter { it.first == "usage.player" }.map { it.second }
        assertEquals(listOf<Any?>("pause", "play", "speed", "seek"), did.map { it["action"] })
        assertEquals("1.5", did[2]["detail"])
        assertEquals("forward", did[3]["detail"])
        val viewing = reports.metrics.single { it.first == "usage.viewing" }.second
        assertEquals(REQUEST.titleId, viewing["title.id"])
        assertEquals("Arrival", viewing["title.name"])
        assertEquals(DURATION_MS / 1_000, viewing["duration_s"])
        assertEquals(true, viewing["last"])
    }

    /** Signs in to a server that collects usage data, as the apps do. */
    private suspend fun collectUsage(sink: TelemetrySink) = TelemetrySetup(
        TelemetryApp.MACOS,
        object : TelemetryStore {
            override var saved: String? = null
        },
        ask = { TelemetryAnswer.Server("1", ClientTelemetry(environment = "test", macosDsn = "dsn", usage = true)) },
        start = { sink },
    ).follow(flowOf(TelemetryAccount("https://quay.test", "p-1", "Ada", flowOf(true))))

    private fun DesktopComposeUiTest.showPlayer(opened: (PlayerSession) -> Unit): FakePlayer {
        val fake = FakePlayer()
        setContent {
            fake.dispatcher = rememberCoroutineScope().coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
            PlayerScreen(
                request = REQUEST,
                processing = null,
                store = store,
                backend = FakeBackend,
                hostScope = scope,
                window = PageWindow,
                close = {},
                newPlayer = fake::newPlayer,
                extras = {
                    opened(it)
                    PlayerExtras.None
                },
                insets = WindowInsets(0),
            )
        }
        waitUntil(timeoutMillis = OPEN_TIMEOUT_MS) { fake.engine.sessions.isNotEmpty() }
        waitForIdle()
        return fake
    }

    private fun DesktopComposeUiTest.idle(ms: Long) {
        mainClock.advanceTimeBy(ms)
        waitForIdle()
    }

    private class RecordedTelemetry : TelemetrySink {
        val metrics = CopyOnWriteArrayList<Pair<String, Map<String, Any>>>()

        override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) {
            metrics += name to attributes
        }

        override fun problem(kind: String, title: String, attributes: Map<String, Any>) = Unit

        override fun user(account: TelemetryAccount?) = Unit

        override fun close() = Unit
    }

    private object FakeBackend : PlayerBackend {
        override suspend fun open(videoId: String) = PlayerStream("fake://$videoId.m3u8")
    }

    private object PageWindow : PlayerWindow {
        override val isFullscreen = false
        override val canFullscreen = false
        override val fullscreenTransitions: Flow<FullscreenTransition> = emptyFlow()
        override val pointer: Flow<PointerActivity> = emptyFlow()

        override fun setFullscreen(fullscreen: Boolean) = Unit

        override fun hideCursorUntilMouseMoves() = Unit
    }

    private companion object {
        const val WIDTH = 915
        const val HEIGHT = 412
        const val DURATION_MS = 2 * 60 * 60 * 1_000L
        const val TICK_MS = 300L
        const val OPEN_TIMEOUT_MS = 10_000L
        val REQUEST = PlaybackRequest(
            titleId = "0195a000-0000-7000-8000-000000000001",
            videoId = "0195a000-0000-7000-8000-000000000002",
            title = "Arrival",
            episodeId = null,
            subtitle = null,
        )
    }
}
