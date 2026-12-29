package quay.ui.shared

import androidx.compose.runtime.remember
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import quay.api.QuayApiClient
import quay.api.generated.models.ClientTelemetry
import quay.telemetry.Telemetry
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryAnswer
import quay.telemetry.TelemetryApp
import quay.telemetry.TelemetrySetup
import quay.telemetry.TelemetrySink
import quay.telemetry.TelemetryStore
import quay.telemetry.Usage
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.SearchUsage
import quay.ui.shared.screens.SharedSettingsScreen
import quay.ui.shared.screens.USAGE_SWITCH_TAG
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the app reports of its use, and the switch in the settings that ends it. */
@OptIn(ExperimentalTestApi::class)
internal class UsageReportsTest : SharedScreenFixture() {
    private val metrics = CopyOnWriteArrayList<Pair<String, Map<String, Any>>>()
    private val shares = MutableStateFlow(true)

    @Test
    fun `a search and the title opened from it are reported with where they came from`() {
        search()
        val search = metrics.single { it.first == "usage.search" }.second
        assertEquals("mov tes" to 1, search["query"] to search["results"])
        val opened = metrics.single { it.first == "usage.title_opened" }.second
        assertEquals(listOf<Any?>(MOVIE, "Test Movie"), listOf(opened["title.id"], opened["title.name"]))
        assertEquals(
            listOf<Any?>("search", "results", "mov tes"),
            listOf("from", "from.row", "from.query").map(opened::get),
        )
        val screens = metrics.filter { it.first == "usage.screen" }.map { it.second["screen"] }.distinct()
        assertEquals(listOf<Any?>("home", "search"), screens.take(2))
    }

    /** Searches the library and opens what it finds, with [found] in between. */
    private fun search(found: ComposeUiTest.() -> Unit = {}) = collecting {
        val offline = MockEngine.create {
            dispatcher = Dispatchers.Unconfined
            addHandler { throw IOException("offline") }
        }
        platform = FakePlatform(QuayApiClient("https://quay.test", { "secret" }, offline))
        val searches = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        render("usage-search", 1280, 820, waitFor = "Your library", content = {
            val viewModel = remember { HomeViewModel(session.library) }
            QuayApp(viewModel, session, platform, applyTheme = false, searchRequests = searches)
        }) {
            waitUntil(timeoutMillis = 20_000) { Usage.offered.value }
            searches.tryEmit(Unit)
            waitForIdle()
            onNodeWithText("Search movies and shows").performTextInput("mov tes")
            waitUntil(timeoutMillis = 20_000) { onAllNodesWithText("Test Movie").fetchSemanticsNodes().isNotEmpty() }
            found()
            onNodeWithText("Test Movie").performClick()
            waitUntil(timeoutMillis = 20_000) { metrics.any { it.first == "usage.title_opened" } }
        }
    }

    @Test
    fun `a search typed while nothing is shared stays private`() {
        shares.value = false
        search {
            shares.value = true
            waitUntil(timeoutMillis = 20_000) { Usage.session.value != null }
        }
        assertEquals(emptyList(), metrics.filter { it.first == "usage.search" })
        val opened = metrics.single { it.first == "usage.title_opened" }.second
        assertEquals(listOf<Any?>("results", null), listOf("from.row", "from.query").map(opened::get))
    }

    @Test
    fun `results that arrive after the next search was typed do not count as shared with it`() = collecting {
        shares.value = false
        eventually { Usage.offered.value && Usage.session.value == null }
        val usage = SearchUsage()
        usage.typed("private")
        shares.value = true
        eventually { Usage.session.value != null }
        usage.typed("mov")
        runBlocking {
            usage.answered("private", 3)
            usage.answered("mov", 1)
        }
        assertEquals(listOf<Any?>("mov"), metrics.filter { it.first == "usage.search" }.map { it.second["query"] })
    }

    private fun eventually(condition: () -> Boolean) = runBlocking {
        withTimeout(20_000) { while (!condition()) delay(10) }
    }

    @Test
    fun `the settings say what is collected and turn it off`() = collecting {
        runBlocking { store.powerSync.execute(PROFILE_ROW, listOf(PROFILE)) }
        render("usage-settings", 412, 1600, waitFor = "Share usage data", content = {
            SharedSettingsScreen(session.profiles, onBack = {}, session = session, platform = platform)
        }) {
            expect("Usage data")
            waitForIdle()
            onNodeWithTag(USAGE_SWITCH_TAG).assertIsOn().performClick()
            // The choice goes through the database.
            waitUntil(timeoutMillis = 20_000) {
                onAllNodes(hasTestTag(USAGE_SWITCH_TAG) and isOff()).fetchSemanticsNodes().isNotEmpty()
            }
            // This store has no server to save it on.
            expect("Couldn’t save this. It applies on this device until Quay restarts.")
        }
    }

    @Test
    fun `where the server collects nothing there is nothing to turn off`() {
        render("usage-none", 412, 1600, waitFor = "Link account", content = {
            SharedSettingsScreen(session.profiles, onBack = {}, session = session, platform = platform)
        }) {
            assertEquals(0, onAllNodesWithTag(USAGE_SWITCH_TAG).fetchSemanticsNodes().size)
        }
    }

    /** Runs [test] signed in to a server that collects usage data. */
    private fun collecting(test: () -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val setup = TelemetrySetup(
            TelemetryApp.MACOS,
            object : TelemetryStore {
                override var saved: String? = null
            },
            ask = {
                TelemetryAnswer.Server("1", ClientTelemetry(environment = "test", macosDsn = "dsn", usage = true))
            },
            start = { Recorder() },
        )
        scope.launch { setup.follow(flowOf(TelemetryAccount("https://quay.test", PROFILE, "Ada", shares))) }
        Usage.appShown(true)
        try {
            test()
        } finally {
            Usage.appShown(false)
            runBlocking { scope.coroutineContext.job.cancelAndJoin() }
            Telemetry.use(null)
        }
    }

    private inner class Recorder : TelemetrySink {
        override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) {
            metrics += name to attributes
        }

        override fun problem(kind: String, title: String, attributes: Map<String, Any>) = Unit

        override fun user(account: TelemetryAccount?) = Unit

        override fun close() = Unit
    }

    private companion object {
        const val PROFILE_ROW = "INSERT OR REPLACE INTO profiles (id, username, share_usage, updated_at) " +
            "VALUES (?, 'ada', 1, '2026-12-23 00:00:00+00')"
    }
}
