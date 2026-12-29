package quay.data.sync

import com.powersync.DatabaseDriverFactory
import com.powersync.ExperimentalPowerSyncAPI
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import com.powersync.sync.configureSyncHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import quay.api.QuayApiClient
import quay.data.model.ProfileId
import quay.data.repository.ArtworkRepository
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A profile's sync stream paused while nobody uses the app, as the phone does in the background. */
class ProfileSyncStorePauseTest {
    private val profileId = ProfileId("01950000-0000-7000-8000-000000000002")

    @Test
    fun `a paused store opens no sync stream until it resumes, then catches up`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("quay-powersync-pause-")
        val hash = "LEHV6nWB2yk8pyo0adR*.7kCMdnj"
        val row = buildJsonObject {
            put(
                "data",
                buildJsonObject {
                    put("path", JsonPrimitive("/poster.jpg"))
                    put("blurhash", JsonPrimitive(hash))
                },
            )
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val api =
            QuayApiClient("https://quay.example.test", {
                "quay_secret"
            }, MockEngine { respond("", HttpStatusCode.NoContent) })
        val streams = AtomicInteger()
        val sync = newCheckpointSyncClient(profileId, "unused", AtomicReference(row), "image_placeholders")
        sync.plugin(HttpSend).intercept { request ->
            if (request.url.buildString().contains("/sync/stream")) streams.incrementAndGet()
            execute(request)
        }
        val store = ProfileSyncStore.open(
            profileId = profileId,
            connectionFactory = DatabaseDriverFactory(),
            apiClient = api,
            syncEndpointProvider = { PowerSyncCredentials(endpoint = "https://sync.example.test", token = "jwt") },
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )
        try {
            val artwork = ArtworkRepository(store.session.database)
            store.setPaused(true)
            store.connect(
                SyncOptions(
                    retryDelay = 50.milliseconds,
                    clientConfiguration = SyncClientConfiguration.ExistingClient(sync),
                ),
            )
            delay(500.milliseconds)
            assertEquals(0, streams.get(), "a paused store opened its sync stream")
            assertNull(artwork.watchPlaceholder("/poster.jpg").first())

            store.setPaused(false)
            // Whoever waits for it reads what the stream brought, and doesn't wait again while it is open.
            store.catchUp(10.seconds)
            assertEquals(hash, artwork.watchPlaceholder("/poster.jpg").first())
            withTimeout(1.seconds) { store.catchUp(10.seconds) }
            assertTrue(streams.get() > 0)

            // Paused again, the stream closes.
            store.setPaused(true)
            withTimeout(10.seconds) { while (store.powerSync.currentStatus.connected) delay(20.milliseconds) }
            val opened = streams.get()
            delay(300.milliseconds)
            assertEquals(opened, streams.get(), "a paused store reconnected")
        } finally {
            store.close()
            scope.cancel()
            sync.close()
            api.close()
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Back in the app just as its sync pauses: the pause is cancelled while the stream is still ending. The next
     * stream then failed on the lock of the last one, outside of anything that catches it, and Quay crashed.
     */
    @OptIn(ExperimentalPowerSyncAPI::class)
    @Test
    fun `resuming while a cancelled pause still ends the stream waits for it`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("quay-powersync-pause-cancelled-")
        val uncaught = AtomicReference<Throwable?>(null)
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, failure -> uncaught.set(failure) },
        )
        val api =
            QuayApiClient("https://quay.example.test", {
                "quay_secret"
            }, MockEngine { respond("", HttpStatusCode.NoContent) })
        val streams = AtomicInteger()
        val ending = CompletableDeferred<Unit>()
        val end = CompletableDeferred<Unit>()
        val asked = AtomicInteger()
        val sync = HttpClient(
            MockEngine {
                streams.incrementAndGet()
                awaitCancellation()
            },
        ) { configureSyncHttpClient() }
        val store = ProfileSyncStore.open(
            profileId = profileId,
            connectionFactory = DatabaseDriverFactory(),
            apiClient = api,
            syncEndpointProvider = {
                // The first stream takes its time to end, as on a phone that just woke up.
                if (asked.incrementAndGet() == 1) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            ending.complete(Unit)
                            end.await()
                        }
                    }
                }
                PowerSyncCredentials(endpoint = "https://sync.example.test", token = "jwt")
            },
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )
        try {
            store.connect(
                SyncOptions(
                    retryDelay = 50.milliseconds,
                    clientConfiguration = SyncClientConfiguration.ExistingClient(sync),
                ),
            )
            withTimeout(10.seconds) { while (asked.get() == 0) delay(20.milliseconds) }

            val pause = launch(Dispatchers.IO) { store.setPaused(true) }
            withTimeout(10.seconds) { ending.await() }
            pause.cancel()
            val resume = launch(Dispatchers.IO) { store.setPaused(false) }
            delay(500.milliseconds)
            assertNull(uncaught.get(), "the new stream failed while the last one was ending")
            assertEquals(0, streams.get(), "the new stream opened beside the last one")

            end.complete(Unit)
            withTimeout(10.seconds) {
                resume.join()
                while (streams.get() == 0) delay(20.milliseconds)
            }
            assertNull(uncaught.get())
        } finally {
            end.complete(Unit)
            store.close()
            scope.cancel()
            sync.close()
            api.close()
            dir.toFile().deleteRecursively()
        }
    }
}
