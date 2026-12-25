package quay.data.profiles

import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.sync.newCheckpointSyncClient
import quay.data.withTempDir
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A profile that isn't open, lent to a request beside the open one. */
class ProfileLoansTest {
    private val alex = SavedProfile("https://quay.example", "01950000-0000-7000-8000-00000000000a", "Alex", "token-a")
    private val sam = SavedProfile("https://quay.example", "01950000-0000-7000-8000-00000000000b", "Sam", "token-b")
    private val loans = ProfileLoans()

    @Test
    fun `a profile is lent while the request runs, and no longer`() = runBlocking {
        assertEquals("done", loans.lend(sam) { "done".also { assertEquals(sam, loans.lent) } })
        assertNull(loans.lent)

        assertFailsWith<IllegalStateException> { loans.lend<String>(sam) { error("no such title") } }
        assertNull(loans.lent)
    }

    @Test
    fun `opening the profile ends the loan, once what it opened has closed`() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        var closed = false
        val request = async {
            loans.lend<String>(sam) {
                try {
                    opened.complete(Unit)
                    awaitCancellation()
                } finally {
                    // A database takes a moment to close.
                    withContext(NonCancellable) { delay(50.milliseconds) }
                    closed = true
                }
            }
        }
        opened.await()

        loans.end(alex.profileId)
        assertEquals(sam, loans.lent, "another profile's loan goes on")
        loans.end(sam.profileId)

        assertTrue(closed)
        assertNull(request.await(), "the request hears that it was stopped")
    }

    @Test
    fun `a request given up closes before the profile can be opened`() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        var closed = false
        val request = launch {
            loans.lend<String>(sam) {
                try {
                    opened.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(50.milliseconds) }
                    closed = true
                }
            }
        }
        opened.await()
        request.cancel()
        yield()

        loans.end(sam.profileId)

        assertTrue(closed)
        request.cancelAndJoin()
    }

    @Test
    fun `requests are lent profiles one after the other`() = runBlocking {
        val open = Collections.synchronizedSet(mutableSetOf<String>())
        val requests = listOf(sam, alex, sam).map { profile ->
            async {
                loans.lend(profile) {
                    assertTrue(open.isEmpty(), "$open is still lent")
                    open += profile.name
                    delay(20.milliseconds)
                    open -= profile.name
                    profile.name
                }
            }
        }
        assertEquals(listOf<String?>("Sam", "Alex", "Sam"), requests.map { it.await() })
    }

    /** Counts the sync streams each profile opens and notes with which token it calls the server. */
    private inner class Device(val dir: Path) {
        val streams = ConcurrentLinkedQueue<String>()
        val tokens = ConcurrentLinkedQueue<String>()
        private val clients = mutableListOf<HttpClient>()

        suspend fun open(host: ActiveProfileHost, profile: SavedProfile) = host.connectSession(
            DatabaseDriverFactory(),
            QuaySessionConfig(
                serverBaseUrl = profile.server,
                profileId = ProfileId(profile.profileId),
                accessTokenProvider = { profile.token },
                syncEndpointProvider = { PowerSyncCredentials("https://sync.example", profile.token) },
                storeOptions = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
                syncOptions = SyncOptions(
                    crudThrottle = 20.milliseconds,
                    retryDelay = 50.milliseconds,
                    clientConfiguration = SyncClientConfiguration.ExistingClient(syncClient(profile)),
                ),
            ),
            MockEngine { request ->
                tokens += "${profile.name}: ${request.headers[HttpHeaders.Authorization]}"
                respond("", HttpStatusCode.NoContent)
            },
        )

        private fun syncClient(profile: SavedProfile) =
            newCheckpointSyncClient(ProfileId(profile.profileId), "unused", AtomicReference(null)).also { client ->
                clients += client
                client.plugin(HttpSend).intercept { request ->
                    if (request.url.buildString().contains("/sync/stream")) {
                        streams += "${profile.name}: ${request.headers[HttpHeaders.Authorization]}"
                    }
                    execute(request)
                }
            }

        fun close() = clients.forEach { it.close() }
    }

    @Test
    fun `a lent profile has its own token and history beside the open one, and nothing of it stays connected`() =
        withTempDir { dir ->
            val device = Device(dir)
            val host = ActiveProfileHost()
            val film = TitleId("01950000-0000-7000-8000-000000000001")
            try {
                val open = device.open(host, alex)
                loans.lend(sam) {
                    val lent = ActiveProfileHost()
                    try {
                        val store = device.open(lent, sam)
                        store.catchUp(10.seconds)
                        lent.progressRepository.saveProgress(
                            ProfileId(sam.profileId),
                            film,
                            null,
                            60.0,
                            6_000.0,
                            false,
                            Clock.System.now(),
                        )
                        val progress = lent.progressRepository.watchProfileProgress(ProfileId(sam.profileId)).first()
                        assertEquals(listOf(film), progress.map { it.titleId })
                        withTimeout(10.seconds) {
                            while (device.tokens.toList().none { it.startsWith("Sam") }) delay(20.milliseconds)
                        }
                    } finally {
                        lent.close()
                    }
                }

                assertEquals(open, host.activeStore, "the open profile stays open")
                for (profile in listOf(alex, sam)) {
                    val id = ProfileId(profile.profileId)
                    assertEquals(emptyList(), host.progressRepository.watchProfileProgress(id).first(), profile.name)
                }
                // Alex's stream comes back every time it ends, and Sam's no more.
                val before = device.streams.toList()
                withTimeout(10.seconds) {
                    while (device.streams.toList().size < before.size + 3) delay(20.milliseconds)
                }
                assertEquals(setOf("Alex: Token token-a"), device.streams.toList().drop(before.size).toSet())
                assertEquals(setOf("Alex: Token token-a", "Sam: Token token-b"), device.streams.toList().toSet())
                assertEquals(setOf("Sam: Bearer token-b"), device.tokens.toList().toSet(), "what Sam watched, as Sam")
            } finally {
                host.close()
                device.close()
            }
        }
}
