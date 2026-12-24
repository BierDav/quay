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
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import quay.api.QuayApiClient
import quay.data.di.ActiveProfileHost
import quay.data.di.KeyValueSessionStore
import quay.data.di.QuaySessionConfig
import quay.data.di.QuaySessionKeys
import quay.data.di.SessionPersistenceException
import quay.data.di.parseBootstrapSession
import quay.data.model.EpisodeId
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.model.progressSlotId
import quay.data.repository.ArtworkRepository
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ProfileSyncStoreIntegrationTest {
    private val profileId = ProfileId("01950000-0000-7000-8000-000000000002")
    private val titleId = TitleId("01950000-0000-7000-8000-000000000001")
    private val episodeId = EpisodeId("01950000-0000-7000-8000-000000000004")
    private val testCreds: suspend () -> PowerSyncCredentials = {
        PowerSyncCredentials(endpoint = "https://sync.example.test", token = "jwt")
    }

    @Test
    fun artworkPreviewsReplicateIntoTheIndexedLookup() {
        for (table in listOf("image_placeholders", "profile_image_placeholders")) {
            withTempDir { dir ->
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
                val api = newCapturingClient(mutableListOf())
                val sync = newCheckpointSyncClient(profileId, titleId.value, AtomicReference(row), table)
                val store = openTestStore(dir, api, scope)
                try {
                    val artwork = ArtworkRepository(store.session.database)
                    assertNull(artwork.watchPlaceholder("/poster.jpg").first())
                    store.connect(
                        SyncOptions(
                            retryDelay = 50.milliseconds,
                            clientConfiguration = SyncClientConfiguration.ExistingClient(sync),
                        ),
                    )
                    val actual = withTimeout(10.seconds) {
                        artwork.watchPlaceholder("/poster.jpg").first { it != null }
                    }
                    assertEquals(hash, actual)
                    assertNull(artwork.watchPlaceholder("/missing.jpg").first())
                } finally {
                    store.close()
                    scope.cancel()
                    sync.close()
                    api.close()
                }
            }
        }
    }

    @Test
    fun `repository writes emit whole-slot PUTs preserving explicit watched=false reset`() = withTempDir { dir ->
        val uploadedOps = mutableListOf<JsonObject>()
        val client = newCapturingClient(uploadedOps)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val host = ActiveProfileHost(scope = scope)
        val store = ProfileSyncStore.open(
            profileId = profileId,
            connectionFactory = DatabaseDriverFactory(),
            apiClient = client,
            syncEndpointProvider = testCreds,
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )
        host.attach(store)
        try {
            val t1 = Instant.parse("2026-12-13T04:00:00Z")
            val t2 = Instant.parse("2026-12-13T04:05:00Z")
            val expectedSlotId = progressSlotId(profileId, titleId, episodeId)

            // First write starts with watched=false; second write resets position to 0 while
            // still keeping watched=false locally. Whole-slot PUT must explicitly carry watched=0
            // so a remote device's watched=true is cleanly overridden rather than preserved.
            val createdId = host.progressRepository.saveProgress(
                profileId,
                titleId,
                episodeId,
                305.5,
                2700.0,
                false,
                t1,
            )
            val resetId = host.progressRepository.saveProgress(
                profileId,
                titleId,
                episodeId,
                0.0,
                null,
                false,
                t2,
            )
            assertEquals(expectedSlotId, createdId)
            assertEquals(expectedSlotId, resetId)

            store.uploadPending()

            assertEquals(2, uploadedOps.size)
            val firstOp = uploadedOps[0]
            val resetOp = uploadedOps[1]
            assertEquals("PUT", firstOp.getValue("op").jsonPrimitive.content)
            assertEquals("PUT", resetOp.getValue("op").jsonPrimitive.content)
            assertEquals(expectedSlotId, firstOp.getValue("id").jsonPrimitive.content)
            assertEquals(expectedSlotId, resetOp.getValue("id").jsonPrimitive.content)
            assertNotEquals(
                firstOp.getValue("opId").jsonPrimitive.content,
                resetOp.getValue("opId").jsonPrimitive.content,
            )

            val firstData = firstOp.getValue("data").jsonObject
            assertEquals("2700.0", firstData.getValue("duration_seconds").jsonPrimitive.content)
            assertEquals(t1.toString(), firstData.getValue("duration_updated_at").jsonPrimitive.content)

            val resetData = resetOp.getValue("data").jsonObject
            assertFalse(resetData.getValue("position_seconds").jsonPrimitive.isString)
            assertEquals("0.0", resetData.getValue("position_seconds").jsonPrimitive.content)
            assertEquals("2700.0", resetData.getValue("duration_seconds").jsonPrimitive.content)
            // Offline reset preserves local display duration while keeping its original
            // duration_updated_at (t1, NOT t2) so a newer duration on another device wins.
            assertEquals(t1.toString(), resetData.getValue("duration_updated_at").jsonPrimitive.content)
            assertEquals("0", resetData.getValue("watched").jsonPrimitive.content)
            assertEquals(t1.toString(), resetData.getValue("created_at").jsonPrimitive.content)
            assertEquals(t2.toString(), resetData.getValue("updated_at").jsonPrimitive.content)
            assertNull(store.powerSync.getNextCrudTransaction())

            val persisted = host.progressRepository.watchProfileProgress(profileId).first().single()
            assertEquals(expectedSlotId, persisted.id)
            assertEquals(0.0, persisted.positionSeconds)
            assertEquals(2700.0, persisted.durationSeconds)
            assertEquals(false, persisted.watched)

            // Explicitly supplying a new duration advances duration_updated_at to t3; a slot
            // without any known duration omits duration_updated_at.
            val t3 = Instant.parse("2026-12-13T04:10:00Z")
            host.progressRepository.saveProgress(profileId, titleId, episodeId, 15.0, 2820.0, false, t3)
            val movieOnlyTitle = TitleId("01950000-0000-7000-8000-000000000099")
            host.progressRepository.saveProgress(profileId, movieOnlyTitle, null, 0.0, null, false, t3)
            store.uploadPending()
            assertEquals(4, uploadedOps.size)
            val updatedDurData = uploadedOps[2].getValue("data").jsonObject
            assertEquals("2820.0", updatedDurData.getValue("duration_seconds").jsonPrimitive.content)
            assertEquals(t3.toString(), updatedDurData.getValue("duration_updated_at").jsonPrimitive.content)
            val noDurData = uploadedOps[3].getValue("data").jsonObject
            assertNull(noDurData["duration_seconds"])
            assertNull(noDurData["duration_updated_at"])
        } finally {
            host.close()
            client.close()
        }
    }

    @Test
    fun `connected SDK automatically uploads offline writes after retry and replicates to second profile DB`() =
        withTempDir { dirA ->
            withTempDir { dirB ->
                val expectedSlotId = progressSlotId(profileId, titleId, episodeId)
                val uploadedOpIds = mutableListOf<String>()
                val uploadedRow = CompletableDeferred<JsonObject>()
                val replicatedRow = AtomicReference<JsonObject?>(null)
                val uploadClient = newRetryThenSucceedClient(uploadedOpIds, uploadedRow, replicatedRow)
                val syncStreamClient = newCheckpointSyncClient(profileId, expectedSlotId, replicatedRow)
                val syncOptions = SyncOptions(
                    crudThrottle = 20.milliseconds,
                    retryDelay = 50.milliseconds,
                    clientConfiguration = SyncClientConfiguration.ExistingClient(syncStreamClient),
                )

                val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val hostA = ActiveProfileHost(scopeA)
                val hostB = ActiveProfileHost(scopeB)
                val driverFactory = DatabaseDriverFactory()
                val storeA = openTestStore(dirA, uploadClient, scopeA)
                hostA.attach(storeA)
                try {
                    val now = Instant.parse("2026-12-13T04:20:00Z")
                    hostA.progressRepository.saveProgress(
                        profileId = profileId,
                        titleId = titleId,
                        episodeId = episodeId,
                        positionSeconds = 942.5,
                        durationSeconds = 2700.0,
                        watched = false,
                        now = now,
                    )

                    storeA.connect(syncOptions)
                    withTimeout(10.seconds) { uploadedRow.await() }
                    assertEquals(2, uploadedOpIds.size)
                    assertEquals(uploadedOpIds[0], uploadedOpIds[1])
                    hostA.disconnect()

                    // Boot device B offline-first via openOrConnect(null), then transition into an
                    // authenticated connected session via connectSession() and verify replication.
                    hostB.openOrConnect(
                        connectionFactory = driverFactory,
                        session = null,
                        localOptions = ProfileSyncStoreOptions(dbDirectory = dirB.toString()),
                    )
                    assertNull(hostB.activeStore?.connector)

                    hostB.connectSession(
                        connectionFactory = driverFactory,
                        config = QuaySessionConfig(
                            serverBaseUrl = "https://quay.example.test",
                            profileId = profileId,
                            accessTokenProvider = { "quay_secret" },
                            syncEndpointProvider = testCreds,
                            storeOptions = ProfileSyncStoreOptions(dbDirectory = dirB.toString()),
                            syncOptions = syncOptions,
                        ),
                        apiClient = uploadClient,
                    )
                    val replicated = withTimeout(10.seconds) {
                        hostB.progressRepository.watchProfileProgress(profileId)
                            .first { items -> items.any { it.id == expectedSlotId } }
                            .single()
                    }
                    assertEquals(expectedSlotId, replicated.id)
                    assertEquals(942.5, replicated.positionSeconds)
                    assertEquals(2700.0, replicated.durationSeconds)
                    assertEquals(false, replicated.watched)
                    assertEquals(now, replicated.updatedAt)

                    // Sign out falls back cleanly to an isolated local offline-first SQLite store.
                    hostB.signOut(
                        connectionFactory = driverFactory,
                        localOptions = ProfileSyncStoreOptions(dbDirectory = dirB.toString()),
                    )
                    assertNull(hostB.activeStore?.connector)
                    assertEquals(ActiveProfileHost.LOCAL_PROFILE_ID, hostB.activeStore?.profileId)
                } finally {
                    hostA.close()
                    hostB.close()
                    syncStreamClient.close()
                    uploadClient.close()
                }
            }
        }

    @Test
    fun `bootstrap session parser validates complete config and closed host rejects attach cleanly`() =
        withTempDir { dir ->
            assertNull(parseBootstrapSession { null })
            assertNull(
                parseBootstrapSession { key ->
                    mapOf(
                        QuaySessionKeys.SERVER_URL to "ftp://invalid.example.test",
                        QuaySessionKeys.PROFILE_ID to profileId.value,
                        QuaySessionKeys.ACCESS_TOKEN to "token",
                        QuaySessionKeys.SYNC_ENDPOINT to "https://sync.example.test",
                        QuaySessionKeys.SYNC_TOKEN to "jwt",
                    )[key]
                },
            )
            assertNull(
                parseBootstrapSession { key ->
                    mapOf(
                        QuaySessionKeys.SERVER_URL to "https://",
                        QuaySessionKeys.PROFILE_ID to profileId.value,
                        QuaySessionKeys.ACCESS_TOKEN to "token",
                        QuaySessionKeys.SYNC_ENDPOINT to "https://sync.example.test",
                        QuaySessionKeys.SYNC_TOKEN to "jwt",
                    )[key]
                },
            )
            val parsed = parseBootstrapSession { key ->
                mapOf(
                    QuaySessionKeys.SERVER_URL to "https://quay.example.test",
                    QuaySessionKeys.PROFILE_ID to profileId.value,
                    QuaySessionKeys.ACCESS_TOKEN to "quay_secret",
                    QuaySessionKeys.SYNC_ENDPOINT to "https://sync.example.test",
                    QuaySessionKeys.SYNC_TOKEN to "jwt",
                )[key]
            }
            assertNotNull(parsed)
            assertEquals("https://quay.example.test", parsed.serverBaseUrl)
            assertEquals(profileId, parsed.profileId)
            assertEquals("quay_secret", parsed.accessTokenProvider())
            assertEquals("https://sync.example.test", parsed.syncEndpointProvider().endpoint)

            val host = ActiveProfileHost(CoroutineScope(SupervisorJob() + Dispatchers.IO))
            host.close()
            assertFailsWith<CancellationException> {
                host.openLocal(
                    connectionFactory = DatabaseDriverFactory(),
                    options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
                )
            }
            val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val preOpenedStore = ProfileSyncStore.openLocal(
                profileId = ActiveProfileHost.LOCAL_PROFILE_ID,
                connectionFactory = DatabaseDriverFactory(),
                scope = externalScope,
                options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
            )
            try {
                assertFailsWith<CancellationException> {
                    host.attach(preOpenedStore)
                }
            } finally {
                externalScope.cancel()
            }
            assertNull(host.activeStore)
        }

    @Test
    fun `signOut clears persisted session across simulated restart and supports repeated signOut and close`() =
        withTempDir { dir ->
            val persistedPrefs = mutableMapOf(
                QuaySessionKeys.SERVER_URL to "https://quay.example.test",
                QuaySessionKeys.PROFILE_ID to profileId.value,
                QuaySessionKeys.ACCESS_TOKEN to "quay_secret",
                QuaySessionKeys.SYNC_ENDPOINT to "https://sync.example.test",
                QuaySessionKeys.SYNC_TOKEN to "jwt",
            )
            val sessionStore = KeyValueSessionStore(
                readValue = { key -> persistedPrefs[key] },
                clearValues = {
                    persistedPrefs.clear()
                    true
                },
            )
            val driverFactory = DatabaseDriverFactory()
            val localOptions = ProfileSyncStoreOptions(dbDirectory = dir.toString())
            val firstLaunchHost = ActiveProfileHost(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                sessionStore = sessionStore,
            )
            try {
                assertNotNull(sessionStore.load())
                firstLaunchHost.signOut(connectionFactory = driverFactory, localOptions = localOptions)
                // Second signOut reopens the same local SQLite filename cleanly without double-opening.
                firstLaunchHost.signOut(connectionFactory = driverFactory, localOptions = localOptions)
                assertNull(sessionStore.load())
                assertEquals(ActiveProfileHost.LOCAL_PROFILE_ID, firstLaunchHost.activeStore?.profileId)
            } finally {
                firstLaunchHost.close()
                // Closing an already-closed host is idempotent.
                firstLaunchHost.close()
            }

            val restartedHost = ActiveProfileHost(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                sessionStore = sessionStore,
            )
            try {
                restartedHost.openOrConnect(connectionFactory = driverFactory, localOptions = localOptions)
                assertNull(restartedHost.activeStore?.connector)
                assertEquals(ActiveProfileHost.LOCAL_PROFILE_ID, restartedHost.activeStore?.profileId)
            } finally {
                restartedHost.close()
            }
        }

    @Test
    fun `signOut retries disk commit after failed in-memory clear`() = withTempDir { dir ->
        val driverFactory = DatabaseDriverFactory()
        val localOptions = ProfileSyncStoreOptions(dbDirectory = dir.toString())
        val diskPrefs = mutableMapOf(
            QuaySessionKeys.SERVER_URL to "https://quay.example.test",
            QuaySessionKeys.PROFILE_ID to profileId.value,
            QuaySessionKeys.ACCESS_TOKEN to "quay_secret",
            QuaySessionKeys.SYNC_ENDPOINT to "https://sync.example.test",
            QuaySessionKeys.SYNC_TOKEN to "jwt",
        )
        // Model SharedPreferencesImpl: commitToMemory() empties in-memory keys BEFORE writeToFile()
        // runs, so a failed disk write leaves memory empty while disk still holds the old credentials.
        val memoryPrefs = diskPrefs.toMutableMap()
        var failDiskWrite = true
        var diskCommitAttempts = 0
        val sessionStore = KeyValueSessionStore(
            readValue = { key -> memoryPrefs[key] },
            clearValues = {
                diskCommitAttempts += 1
                memoryPrefs.clear()
                if (failDiskWrite) {
                    false
                } else {
                    diskPrefs.clear()
                    true
                }
            },
        )
        val host = ActiveProfileHost(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            sessionStore = sessionStore,
        )
        try {
            val activeStore = host.openLocal(driverFactory, profileId = profileId, options = localOptions)

            assertFailsWith<SessionPersistenceException> {
                host.signOut(connectionFactory = driverFactory, localOptions = localOptions)
            }
            assertTrue(memoryPrefs.isEmpty())
            assertTrue(diskPrefs.isNotEmpty())

            // Retry must still attempt a real synchronous disk commit even though memory is empty.
            assertFailsWith<SessionPersistenceException> {
                host.signOut(connectionFactory = driverFactory, localOptions = localOptions)
            }
            assertEquals(2, diskCommitAttempts)
            assertSame(activeStore, host.activeStore)

            failDiskWrite = false
            host.signOut(connectionFactory = driverFactory, localOptions = localOptions)
            assertEquals(3, diskCommitAttempts)
            assertTrue(diskPrefs.isEmpty())
            assertEquals(ActiveProfileHost.LOCAL_PROFILE_ID, host.activeStore?.profileId)
        } finally {
            host.close()
        }
    }

    @Test
    fun `reattaching active authenticated store preserves owned client and cancelled reattach keeps store open`() =
        withTempDir { dir ->
            val driverFactory = DatabaseDriverFactory()
            val localOptions = ProfileSyncStoreOptions(dbDirectory = dir.toString())
            val enteredLoad = CountDownLatch(1)
            val releaseLoad = CountDownLatch(1)
            val blockingStore = KeyValueSessionStore(
                readValue = { key ->
                    if (key == QuaySessionKeys.SERVER_URL) {
                        enteredLoad.countDown()
                        releaseLoad.await(5, TimeUnit.SECONDS)
                        error("abort test switch")
                    }
                    null
                },
            )
            val uploadedOpIds = CopyOnWriteArrayList<String>()
            val syncStreamClient = newCheckpointSyncClient(
                profileId,
                expectedSlotId = progressSlotId(profileId, titleId, null),
                replicatedRow = AtomicReference(null),
            )
            val mockEngine = MockEngine { request ->
                val ops = Json.parseToJsonElement((request.body as TextContent).text)
                    .jsonObject.getValue("operations").jsonArray
                ops.forEach { uploadedOpIds += it.jsonObject.getValue("opId").jsonPrimitive.content }
                respond("", HttpStatusCode.NoContent, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val host = ActiveProfileHost(scope = scope, sessionStore = blockingStore)
            try {
                val activeStore = host.connectSession(
                    connectionFactory = driverFactory,
                    config = QuaySessionConfig(
                        serverBaseUrl = "https://quay.example.test",
                        profileId = profileId,
                        accessTokenProvider = { "quay_secret" },
                        syncEndpointProvider = testCreds,
                        storeOptions = localOptions,
                        syncOptions = SyncOptions(
                            crudThrottle = 10.seconds,
                            clientConfiguration = SyncClientConfiguration.ExistingClient(syncStreamClient),
                        ),
                    ),
                    engine = mockEngine,
                )

                // Reattaching the active authenticated store is a no-op that preserves ownedApiClient.
                host.attach(activeStore)

                // Cancelling a concurrent attach(activeStore) started UNDISPATCHED while switchMutex
                // is held deterministically suspends on the mutex and must NOT close activeStore.
                val blockerResult = CompletableDeferred<Result<ProfileSyncStore>>()
                val blocker = scope.launch {
                    blockerResult.complete(
                        runCatching {
                            host.openOrConnect(driverFactory, localOptions = localOptions)
                        },
                    )
                }
                assertTrue(enteredLoad.await(5, TimeUnit.SECONDS))
                val cancelledReattach = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    host.attach(activeStore)
                }
                cancelledReattach.cancel()
                releaseLoad.countDown()
                blocker.join()
                cancelledReattach.join()
                assertTrue(blockerResult.await().isFailure)

                assertSame(activeStore, host.activeStore)
                val now = Instant.parse("2026-12-13T04:30:00Z")
                host.progressRepository.saveProgress(profileId, titleId, null, 42.0, 600.0, false, now)
                activeStore.uploadPending()
                // The sync uploads what is queued too, and may send this operation at the same time.
                assertEquals(1, uploadedOpIds.distinct().size)
            } finally {
                host.close()
                syncStreamClient.close()
            }
        }

    @Test
    fun `durable queueId survives reopen and independent local queues derive distinct opIds`() = withTempDir { dirA ->
        withTempDir { dirB ->
            val capturedOpIds = mutableListOf<String>()
            var attempt = 0
            val retryEngine = MockEngine { request ->
                val ops = Json.parseToJsonElement((request.body as TextContent).text)
                    .jsonObject.getValue("operations").jsonArray
                capturedOpIds.add(ops.single().jsonObject.getValue("opId").jsonPrimitive.content)
                attempt += 1
                val status = if (attempt == 1) HttpStatusCode.ServiceUnavailable else HttpStatusCode.NoContent
                respond("", status, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val retryClient = QuayApiClient("https://quay.example.test", { "quay_secret" }, retryEngine)
            val now = Instant.parse("2026-12-13T04:10:00Z")

            val host1 = ActiveProfileHost(CoroutineScope(SupervisorJob() + Dispatchers.IO))
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val store1 = ProfileSyncStore.open(
                profileId = profileId,
                connectionFactory = DatabaseDriverFactory(),
                apiClient = retryClient,
                syncEndpointProvider = testCreds,
                scope = scope1,
                options = ProfileSyncStoreOptions(dbDirectory = dirA.toString()),
            )
            val originalQueueId = store1.queueId
            host1.attach(store1)
            try {
                host1.progressRepository.saveProgress(profileId, titleId, null, 180.0, 7200.0, false, now)
                val retryError = assertFailsWith<SyncUploadRetryException> { store1.uploadPending() }
                assertEquals(HttpStatusCode.ServiceUnavailable.value, retryError.statusCode)
            } finally {
                host1.close()
                scope1.cancel()
            }

            val opsB = mutableListOf<JsonObject>()
            val clientB = newCapturingClient(opsB)
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val reopenedStore = ProfileSyncStore.open(
                profileId = profileId,
                connectionFactory = DatabaseDriverFactory(),
                apiClient = retryClient,
                syncEndpointProvider = testCreds,
                scope = scope2,
                options = ProfileSyncStoreOptions(dbDirectory = dirA.toString()),
            )
            val storeB = ProfileSyncStore.open(
                profileId = profileId,
                connectionFactory = DatabaseDriverFactory(),
                apiClient = clientB,
                syncEndpointProvider = testCreds,
                scope = scopeB,
                options = ProfileSyncStoreOptions(dbDirectory = dirB.toString()),
            )
            val hostB = ActiveProfileHost(CoroutineScope(SupervisorJob() + Dispatchers.IO))
            hostB.attach(storeB)
            try {
                assertEquals(originalQueueId, reopenedStore.queueId)
                reopenedStore.uploadPending()
                assertEquals(2, capturedOpIds.size)
                assertEquals(capturedOpIds[0], capturedOpIds[1])
                assertNull(reopenedStore.powerSync.getNextCrudTransaction())

                hostB.progressRepository.saveProgress(profileId, titleId, null, 180.0, 7200.0, false, now)
                storeB.uploadPending()
                assertNotEquals(originalQueueId, storeB.queueId)
                assertNotEquals(capturedOpIds[0], opsB.single().getValue("opId").jsonPrimitive.content)
            } finally {
                hostB.close()
                reopenedStore.close()
                retryClient.close()
                clientB.close()
                scope2.cancel()
                scopeB.cancel()
            }
        }
    }

    private suspend fun openTestStore(dir: Path, apiClient: QuayApiClient, scope: CoroutineScope): ProfileSyncStore =
        ProfileSyncStore.open(
            profileId = profileId,
            connectionFactory = DatabaseDriverFactory(),
            apiClient = apiClient,
            syncEndpointProvider = testCreds,
            scope = scope,
            options = ProfileSyncStoreOptions(dbDirectory = dir.toString()),
        )

    private fun newRetryThenSucceedClient(
        uploadedOpIds: MutableList<String>,
        uploadedRow: CompletableDeferred<JsonObject>,
        replicatedRow: AtomicReference<JsonObject?>,
    ): QuayApiClient {
        var attempts = 0
        return QuayApiClient(
            baseUrl = "https://quay.example.test",
            tokenProvider = { "quay_secret" },
            engine = MockEngine { request ->
                val op = Json.parseToJsonElement((request.body as TextContent).text)
                    .jsonObject.getValue("operations").jsonArray.single().jsonObject
                uploadedOpIds.add(op.getValue("opId").jsonPrimitive.content)
                attempts += 1
                if (attempts == 1) {
                    respond(
                        content = """{"title":"Unavailable","status":503}""",
                        status = HttpStatusCode.ServiceUnavailable,
                        headers = headersOf(HttpHeaders.ContentType, "application/problem+json"),
                    )
                } else {
                    replicatedRow.set(op)
                    uploadedRow.complete(op)
                    respond(
                        content = "",
                        status = HttpStatusCode.NoContent,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            },
        )
    }

    private fun newCapturingClient(out: MutableList<JsonObject>): QuayApiClient {
        val engine = MockEngine { request ->
            val ops = Json.parseToJsonElement((request.body as TextContent).text)
                .jsonObject.getValue("operations").jsonArray
            ops.forEach { out.add(it.jsonObject) }
            respond("", HttpStatusCode.NoContent, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return QuayApiClient("https://quay.example.test", { "quay_secret" }, engine)
    }

    private fun withTempDir(block: suspend (Path) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("quay-powersync-test-")
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

@OptIn(ExperimentalPowerSyncAPI::class)
internal fun newCheckpointSyncClient(
    profileId: ProfileId,
    expectedSlotId: String,
    replicatedRow: AtomicReference<JsonObject?>,
    table: String = "progress",
): HttpClient = HttpClient(
    MockEngine { request ->
        when {
            request.url.encodedPath.endsWith("/write-checkpoint2.json") -> respond(
                content = """{"data":{"write_checkpoint":"1"}}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )

            request.url.encodedPath.endsWith("/sync/stream") -> {
                val uploaded = replicatedRow.get()
                val ndjson = if (uploaded != null) {
                    buildCheckpointStream(
                        profileId = profileId,
                        table = table,
                        bucketName = if (table == "image_placeholders") "library" else "profile:${profileId.value}",
                        rowId = expectedSlotId,
                        rowData = uploaded.getValue("data").jsonObject,
                    )
                } else {
                    buildEmptyCheckpointStream()
                }
                respond(
                    content = ndjson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/x-ndjson"),
                )
            }

            else -> respond("", HttpStatusCode.NotFound)
        }
    },
) {
    configureSyncHttpClient()
}

private fun buildEmptyCheckpointStream(): String = listOf(
    """{"checkpoint":{"last_op_id":"0","write_checkpoint":"1","buckets":[]}}""",
    """{"checkpoint_complete":{"last_op_id":"0"}}""",
).joinToString(separator = "\n", postfix = "\n")

private fun buildCheckpointStream(
    profileId: ProfileId,
    table: String,
    bucketName: String,
    rowId: String,
    rowData: JsonObject,
): String {
    val dataPayload = buildJsonObject {
        if (table == "progress") put("profile_id", JsonPrimitive(profileId.value))
        for ((key, value) in rowData) {
            put(key, value)
        }
    }
    val encodedData = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(dataPayload.toString()))
    val checkpointFrame = """{"checkpoint":{"last_op_id":"1","write_checkpoint":"1",""" +
        """"buckets":[{"bucket":"$bucketName","count":1,"checksum":0,"priority":3}]}}"""
    val dataFrame = """{"data":{"bucket":"$bucketName","data":[{"op_id":"1","op":"PUT",""" +
        """"object_type":"$table","object_id":"$rowId","checksum":0,"data":$encodedData}]}}"""
    return listOf(
        checkpointFrame,
        dataFrame,
        """{"checkpoint_complete":{"last_op_id":"1"}}""",
    ).joinToString(separator = "\n", postfix = "\n")
}
