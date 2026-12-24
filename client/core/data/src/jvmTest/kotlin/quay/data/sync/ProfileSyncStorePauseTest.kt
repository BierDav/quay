package quay.data.sync

import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.sync.SyncClientConfiguration
import com.powersync.sync.SyncOptions
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
}
