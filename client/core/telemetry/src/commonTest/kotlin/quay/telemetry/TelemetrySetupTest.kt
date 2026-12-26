package quay.telemetry

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import quay.api.generated.models.ClientTelemetry
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TelemetrySetupTest {
    private val store = object : TelemetryStore {
        override var saved: String? = null
    }
    private val answers = mutableMapOf<String, TelemetryAnswer>()
    private val started = mutableListOf<TelemetryConfig>()
    private val steps = mutableListOf<String>()
    private val sink = RecordingSink()
    private val alice = TelemetryAccount("https://a.example", "1", "Alice")

    @AfterTest
    fun stop() = Telemetry.use(null)

    @Test
    fun reportsWhereTheServerSaysAndRemembersIt() = runTest {
        answers[alice.server] = sentry("dsn-a")
        follow(alice)
        assertEquals(listOf("dsn-a"), started.map { it.dsn })
        assertEquals(alice, sink.user)

        // The next start reports before the server is asked.
        Telemetry.use(null)
        started.clear()
        setup().startSaved()
        assertEquals(listOf("dsn-a"), started.map { it.dsn })
    }

    @Test
    fun anAppWithOneServerReportsBeforeSigningIn() = runTest {
        answers[alice.server] = sentry("dsn-a")
        backgroundScope.launch { setup().follow(MutableStateFlow(null), alice.server) }
        runCurrent()
        assertEquals(listOf("dsn-a"), started.map { it.dsn })
        assertNull(sink.user)
    }

    @Test
    fun aServerWithoutSentryEndsReporting() = runTest {
        answers[alice.server] = sentry("dsn-a")
        follow(alice)
        answers[alice.server] = TelemetryAnswer.Server("2", null)
        val again = setup().apply { startSaved() }
        follow(alice, again)
        assertNull(store.saved)
        Telemetry.problem("kind", "title")
        assertEquals(emptyList(), sink.problems)
    }

    @Test
    fun offlineItKeepsReportingAsBefore() = runTest {
        answers[alice.server] = sentry("dsn-a")
        follow(alice)
        answers[alice.server] = TelemetryAnswer.Unreachable
        follow(alice, setup().apply { startSaved() })
        assertNotNull(store.saved)
        Telemetry.problem("kind", "see https://a.example/stream/SECRET/x", mapOf("url" to "/stream/SECRET/y", "n" to 1))
        assertEquals(listOf<Map<String, Any>>(mapOf("url" to "/stream/[redacted]/y", "n" to 1)), sink.problems)
    }

    @Test
    fun anotherServersSentryNeverHearsOfThisUser() = runTest {
        answers[alice.server] = sentry("dsn-a")
        follow(alice)
        answers["https://b.example"] = TelemetryAnswer.Unreachable
        follow(TelemetryAccount("https://b.example", "2", "Bob"), setup().apply { startSaved() })
        Telemetry.problem("kind", "title")
        assertEquals(emptyList(), sink.problems)
    }

    @Test
    fun theOldSentryEndsBeforeTheNextStarts() = runTest {
        answers[alice.server] = sentry("dsn-a")
        follow(alice)
        answers[alice.server] = sentry("dsn-b")
        follow(alice, setup().apply { startSaved() })
        assertEquals(listOf("start", "close", "start", "close", "start"), steps)
    }

    @Test
    fun aNewServerVersionLeavesTheSdkRunning() = runTest {
        answers[alice.server] = sentry("dsn-a")
        follow(alice)
        steps.clear()
        answers[alice.server] = sentry("dsn-a", version = "2")
        follow(alice, setup().apply { startSaved() })
        assertEquals(listOf("close", "start", "version 2"), steps)
        assertEquals(alice, sink.user)
    }

    @Test
    fun aConfigurationTheSdkRefusesIsForgotten() = runTest {
        answers[alice.server] = sentry("bad")
        follow(alice)
        assertNull(store.saved)
    }

    @Test
    fun aServerCanDoWithoutReplaysFromTvs() = runTest {
        answers[alice.server] = TelemetryAnswer.Server(
            "1",
            ClientTelemetry(environment = "test", webDsn = "dsn-web", tizenDsn = "dsn-tv", tizenNoReplays = true),
        )
        follow(alice, setup(TelemetryApp.TIZEN))
        assertEquals(listOf("dsn-tv" to false), started.map { it.dsn to it.replays })

        // The others don't ask.
        store.saved = null
        follow(alice)
        assertEquals("dsn-web" to true, started.last().let { it.dsn to it.replays })
    }

    @Test
    fun replaysAreOnWhereTheServerIsTooOldToSay() = runTest {
        store.saved = """{"server":"https://a.example","dsn":"dsn-a","environment":"test","serverVersion":"1"}"""
        setup(TelemetryApp.TIZEN).startSaved()
        assertEquals(true, started.single().replays)
    }

    private fun setup(app: TelemetryApp = TelemetryApp.WEB) = TelemetrySetup(
        app,
        store,
        ask = { answers.getValue(it) },
        updated = { steps += "version ${it.serverVersion}" },
        start = {
            require(it.dsn != "bad")
            steps += "start"
            started += it
            sink
        },
    )

    private fun TestScope.follow(account: TelemetryAccount, setup: TelemetrySetup = setup()) {
        backgroundScope.launch { setup.follow(MutableStateFlow(account)) }
        runCurrent()
    }

    private fun sentry(dsn: String, version: String = "1") =
        TelemetryAnswer.Server(version, ClientTelemetry(environment = "test", webDsn = dsn))

    private inner class RecordingSink : TelemetrySink {
        val problems = mutableListOf<Map<String, Any>>()
        var user: TelemetryAccount? = null

        override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) = Unit

        override fun problem(kind: String, title: String, attributes: Map<String, Any>) {
            problems += attributes
        }

        override fun user(account: TelemetryAccount?) {
            user = account
        }

        override fun close() {
            steps += "close"
        }
    }
}
