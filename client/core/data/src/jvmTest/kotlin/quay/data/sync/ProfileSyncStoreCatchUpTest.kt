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
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import quay.api.QuayApiClient
import quay.data.model.ProfileId
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val FILM = "01950000-0000-7000-8000-000000000301"
private const val TS = "2026-12-24 20:00:00+00"

/** Waiting for what changed elsewhere, on a sync stream that opens at once and brings its data later. */
@OptIn(ExperimentalPowerSyncAPI::class)
class ProfileSyncStoreCatchUpTest {
    private val dir = Files.createTempDirectory("quay-powersync-catch-up-")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streams = CopyOnWriteArrayList<ByteChannel>()
    private val sync = HttpClient(
        MockEngine { request ->
            if (request.url.encodedPath.endsWith("/sync/stream")) {
                val body = ByteChannel(autoFlush = true).also(streams::add)
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/x-ndjson"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        },
    ) { configureSyncHttpClient() }
    private val api = QuayApiClient("https://quay.example.test", { "s" }, MockEngine { respond("") })

    @AfterTest
    fun tearDown() {
        scope.cancel()
        sync.close()
        api.close()
        dir.toFile().deleteRecursively()
    }

    private suspend fun open(): ProfileSyncStore = ProfileSyncStore.open(
        profileId = ProfileId("01950000-0000-7000-8000-000000000002"),
        connectionFactory = DatabaseDriverFactory(),
        apiClient = api,
        syncEndpointProvider = { PowerSyncCredentials(endpoint = "https://sync.example.test", token = "jwt") },
        scope = scope,
        options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
    ).also {
        it.connect(SyncOptions(clientConfiguration = SyncClientConfiguration.ExistingClient(sync)))
    }

    /** The stream number [n], once PowerSync has it open. */
    private suspend fun ProfileSyncStore.stream(n: Int): ByteChannel = withTimeout(10.seconds) {
        while (streams.size < n || !powerSync.currentStatus.connected) delay(10.milliseconds)
        streams[n - 1]
    }

    private suspend fun ByteChannel.bring(vararg lines: String) = lines.forEach { writeStringUtf8(it + "\n") }

    private suspend fun ByteChannel.bringNothing() = bring(
        """{"checkpoint":{"last_op_id":"0","buckets":[]}}""",
        """{"checkpoint_complete":{"last_op_id":"0"}}""",
    )

    private suspend fun ByteChannel.bringFilm() {
        val name = JsonPrimitive("""{"en":"Home Alone"}""")
        val film = """{"kind":"movie","tmdb_id":771,"original_title":"Home Alone","original_language":"en",""" +
            """"name":$name,"overview":"{}","tagline":"{}","genres":"[]","year":1990,"poster":"{}","logo":"{}",""" +
            """"fetched_at":"$TS","added_at":"$TS","created_at":"$TS","updated_at":"$TS"}"""
        bring(
            """{"checkpoint":{"last_op_id":"1","buckets":[""" +
                """{"bucket":"library","count":1,"checksum":0,"priority":3}]}}""",
            """{"data":{"bucket":"library","data":[{"op_id":"1","op":"PUT","object_type":"titles",""" +
                """"object_id":"$FILM","checksum":0,"data":${JsonPrimitive(film)}}]}}""",
            """{"checkpoint_complete":{"last_op_id":"1"}}""",
        )
    }

    @Test
    fun `an open stream is waited for until it has brought something`() = runBlocking {
        val store = open()
        store.stream(1).bringNothing()
        withTimeout(5.seconds) { store.catchUp(10.seconds) }
        withTimeout(1.seconds) { store.catchUp(10.seconds) }

        store.setPaused(true)
        // PowerSync knows when it last synced to the second only.
        delay(2_100.milliseconds)
        store.setPaused(false)
        val again = store.stream(2)
        val waiting = async(Dispatchers.IO) { store.catchUp(10.seconds) }
        delay(300.milliseconds)
        assertFalse(waiting.isCompleted, "the stream is open, but nothing has come yet")
        again.bringNothing()
        withTimeout(5.seconds) { waiting.await() }
        store.close()
    }

    @Test
    fun `a film added while the stream was closed is found once it comes`() = runBlocking {
        val store = open()
        val found = async(Dispatchers.IO) { store.findTitles("home alone", limit = 20, wait = 10.seconds) }
        store.stream(1).also { delay(200.milliseconds) }.bringFilm()
        assertEquals(listOf(FILM), withTimeout(5.seconds) { found.await() }.map { it.summary.id.value })
        store.close()
    }
}
