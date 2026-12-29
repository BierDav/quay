package quay.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import quay.api.generated.models.ClientTelemetry
import quay.telemetry.Telemetry
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryAnswer
import quay.telemetry.TelemetryApp
import quay.telemetry.TelemetrySetup
import quay.telemetry.TelemetrySink
import quay.telemetry.TelemetryStore
import quay.telemetry.Usage
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class ViewingUsageTest {
    private val metrics = mutableListOf<Triple<String, Double, Map<String, Any>>>()
    private var position = 0L
    private val shares = MutableStateFlow(true)
    private val accounts = MutableStateFlow(account("1"))

    @AfterTest
    fun stop() {
        Usage.clock = TimeSource.Monotonic
        Telemetry.use(null)
    }

    @Test
    fun onlyTheTimeItPlaysIsWatched() = runTest {
        val viewing = viewing()
        advanceTimeBy(1.seconds)
        viewing.waited(PlaybackWait.Startup(800.milliseconds, WaitOutcome.PLAYED, 0, null))
        viewing.update(PlaybackPhase.PLAYING)
        advanceTimeBy(60.seconds)
        viewing.update(PlaybackPhase.LOADING)
        viewing.waited(PlaybackWait.Stall(2.seconds, WaitOutcome.PLAYED, 0, StallCause.REBUFFER, 60_000))
        advanceTimeBy(2.seconds)
        viewing.update(PlaybackPhase.PLAYING)
        advanceTimeBy(30.seconds)
        viewing.update(PlaybackPhase.PAUSED)
        advanceTimeBy(60.seconds)
        position = 95_000
        viewing.close()
        viewing.close()
        val (name, seconds, attributes) = metrics.single()
        assertEquals("usage.viewing" to 90.0, name to seconds)
        assertEquals(
            mapOf<String, Any>("percent" to 95L, "finished" to true, "stalls" to 1, "stalled_ms" to 2_000L) +
                mapOf(
                    "startup_ms" to 800L,
                    "first" to true,
                    "last" to true,
                    "title.id" to "t-1",
                    "file.codec" to "hevc",
                ),
            attributes.filterKeys {
                it in setOf("percent", "finished", "stalls", "stalled_ms", "startup_ms", "first", "last") ||
                    it in setOf("title.id", "file.codec")
            },
        )
    }

    @Test
    fun aStartFromBeforeItWasSharedIsNotMeasured() = runTest {
        val viewing = viewing()
        advanceTimeBy(2.seconds)
        // Asked for as the app started, long before it knew who is signed in.
        viewing.waited(PlaybackWait.Startup(9.seconds, WaitOutcome.PLAYED, 0, null))
        viewing.close()
        assertFalse("startup_ms" in metrics.single().third)
    }

    @Test
    fun aLongFilmIsReportedInPieces() = runTest {
        val viewing = viewing()
        viewing.update(PlaybackPhase.PLAYING)
        advanceTimeBy(12.minutes)
        viewing.close()
        assertEquals(listOf(300.0, 300.0, 120.0), metrics.map { it.second })
        assertEquals(listOf<Any?>(true, false, false), metrics.map { it.third["first"] })
        assertEquals(1, metrics.map { it.third["viewing"] }.distinct().size)
    }

    @Test
    fun whatNeverPlayedCountsAsAViewingOfNoTime() = runTest {
        viewing().close()
        assertEquals(listOf(0.0), metrics.map { it.second })
        assertEquals(true, metrics.single().third["first"])
    }

    @Test
    fun seeksInQuickSuccessionAreOne() = runTest {
        val viewing = viewing()
        repeat(5) {
            viewing.sought(it * 10_000L, (it + 1) * 10_000L)
            advanceTimeBy(1.seconds)
        }
        advanceTimeBy(5.seconds)
        viewing.sought(50_000, 20_000)
        viewing.acted("audio", "de")
        viewing.close()
        val actions = metrics.filter { it.first == "usage.player" }.map { it.third }
        assertEquals(listOf<Any?>("seek", "audio", "seek"), actions.map { it["action"] })
        assertEquals(listOf<Any?>("forward", 0L, 50L), listOf("detail", "position_s", "to_s").map(actions[0]::get))
        assertEquals(listOf<Any?>("back", 50L, 20L), listOf("detail", "position_s", "to_s").map(actions[2]::get))
    }

    @Test
    fun onlyWhatIsSharedIsMeasured() = runTest {
        shares.value = false
        val viewing = viewing()
        viewing.update(PlaybackPhase.PLAYING)
        viewing.waited(PlaybackWait.Stall(2.seconds, WaitOutcome.PLAYED, 0, StallCause.REBUFFER, 0))
        viewing.sought(0, 10_000)
        advanceTimeBy(1.seconds)
        shares.value = true
        runCurrent()
        advanceTimeBy(1.seconds)
        viewing.waited(PlaybackWait.Stall(2.seconds, WaitOutcome.PLAYED, 0, StallCause.REBUFFER, 0))
        advanceTimeBy(29.seconds)
        viewing.close()
        val (name, seconds, attributes) = metrics.single()
        assertEquals("usage.viewing" to 30.0, name to seconds)
        assertEquals(listOf<Any?>(true, 0), listOf("first", "stalls").map(attributes::get))
    }

    @Test
    fun theNextProfileIsNotSaidToHaveWatchedIt() = runTest {
        val viewing = viewing()
        viewing.update(PlaybackPhase.PLAYING)
        advanceTimeBy(60.seconds)
        viewing.sought(0, 10_000)
        accounts.value = account("2")
        runCurrent()
        advanceTimeBy(10.minutes)
        viewing.acted("pause")
        viewing.close()
        assertEquals(emptyList(), metrics.map { it.first })
    }

    private fun account(profileId: String) = TelemetryAccount("https://a.example", profileId, "Alice", shares)

    private fun TestScope.viewing(): ViewingUsage {
        Usage.clock = testTimeSource
        val setup = TelemetrySetup(
            TelemetryApp.WEB,
            object : TelemetryStore {
                override var saved: String? = null
            },
            ask = { TelemetryAnswer.Server("1", ClientTelemetry(environment = "test", webDsn = "dsn", usage = true)) },
            start = { Recorder() },
        )
        backgroundScope.launch { setup.follow(accounts) }
        runCurrent()
        return ViewingUsage(
            PlaybackSubject("v-1", "Alien", null, titleId = "t-1", profileId = "1"),
            { position },
            { 100_000L },
            { mapOf("file.codec" to "hevc") },
        ).also {
            it.follow(backgroundScope)
            runCurrent()
        }
    }

    private inner class Recorder : TelemetrySink {
        override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) {
            metrics += Triple(name, value, attributes)
        }

        override fun problem(kind: String, title: String, attributes: Map<String, Any>) = Unit

        override fun user(account: TelemetryAccount?) = Unit

        override fun close() = Unit
    }
}
