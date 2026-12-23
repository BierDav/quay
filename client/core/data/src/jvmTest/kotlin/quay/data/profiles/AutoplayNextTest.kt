package quay.data.profiles

import app.cash.turbine.test
import com.powersync.DatabaseDriverFactory
import com.powersync.connectors.PowerSyncCredentials
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import quay.api.QuayApiClient
import quay.data.model.ProfileId
import quay.data.sync.ProfileSyncStore
import quay.data.sync.ProfileSyncStoreOptions
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A profile's autoplay setting: read from its synced row, changed through the server. */
class AutoplayNextTest {
    private val profileId = ProfileId("01950000-0000-7000-8000-000000000002")
    private val requests = CopyOnWriteArrayList<String>()
    private val answer = AtomicReference(HttpStatusCode.NoContent)
    private var revision = 0

    @Test
    fun `it is on until the profile's synced row turns it off`() = withStore { store ->
        assertTrue(store.autoplayNext.enabled.first(), "no profile row yet")
        store.sync(null)
        assertTrue(store.autoplayNext.enabled.first(), "a row from a server without the setting")
        store.sync(false)
        assertFalse(store.autoplayNext.enabled.first())
    }

    @Test
    fun `an open player follows a choice made here, then one from another device`() = withStore { store ->
        store.sync(true)
        store.autoplayNext.enabled.test {
            assertTrue(awaitItem())
            assertTrue(store.autoplayNext.set(false))
            assertFalse(awaitItem(), "at once, before sync brings it back")
            assertEquals(listOf("PUT /v1/me/settings {\"autoplayNext\":false}"), requests)
            store.sync(false)
            store.sync(true)
            assertTrue(awaitItem())
        }
    }

    @Test
    fun `a choice gives way to a later one that synced while no player was open`() = withStore { store ->
        store.sync(false)
        store.autoplayNext.set(true)
        assertTrue(store.autoplayNext.enabled.first())
        // Sync catches up with this choice and another device's later one together.
        store.sync(false)
        assertFalse(store.autoplayNext.enabled.first())
    }

    @Test
    fun `a choice the server did not take holds on this device`() = withStore { store ->
        answer.set(HttpStatusCode.ServiceUnavailable)
        assertFalse(store.autoplayNext.set(false))
        assertFalse(store.autoplayNext.enabled.first())
    }

    /** Brings the profile's row as sync does, at a new revision; null is a server that has no such setting. */
    private suspend fun ProfileSyncStore.sync(autoplay: Boolean?) {
        powerSync.execute(
            "INSERT OR REPLACE INTO profiles (id, username, autoplay_next, updated_at) VALUES (?, 'ada', ?, ?)",
            listOf(profileId.value, autoplay?.let { if (it) 1L else 0L }, "2026-12-23 01:00:0${revision++}+00"),
        )
    }

    private fun withStore(block: suspend (ProfileSyncStore) -> Unit) = runBlocking<Unit> {
        val dir = Files.createTempDirectory("quay-autoplay-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val engine = MockEngine { request ->
            val body = (request.body as TextContent).text
            requests += "${request.method.value} ${request.url.encodedPath} $body"
            respond("", answer.get())
        }
        val api = QuayApiClient("https://quay.example.test", { "quay_secret" }, engine)
        val store = ProfileSyncStore.open(
            profileId = profileId,
            connectionFactory = DatabaseDriverFactory(),
            apiClient = api,
            syncEndpointProvider = { PowerSyncCredentials(endpoint = "https://sync.example.test", token = "jwt") },
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )
        try {
            block(store)
        } finally {
            store.close()
            scope.cancel()
            api.close()
            dir.toFile().deleteRecursively()
        }
    }
}
