import Quay.FakeServer.FakeQuay
import com.powersync.connectors.PowerSyncCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import quay.api.QuayApiClient
import quay.api.connect.ConnectEvent
import quay.api.connect.ConnectIdentity
import quay.api.connect.ConnectStreamException
import quay.api.connect.connectEvents
import quay.api.generated.models.ConnectCommand
import quay.api.generated.models.ConnectDevice
import quay.api.generated.models.PairingPollDTO
import quay.api.generated.models.PollPairingInputBody
import quay.api.generated.models.ProgressUpdateDTO
import quay.api.generated.models.SendConnectCommandInputBody
import quay.api.generated.models.SessionInputBody
import quay.api.generated.models.StartPairingInputBody
import quay.api.generated.models.SyncOperationDTO
import quay.api.generated.models.UploadSyncInputBody
import quay.data.di.ActiveProfileHost
import quay.data.di.QuaySessionConfig
import quay.data.model.ProfileId
import quay.data.model.TitleId
import quay.data.sync.ProfileSyncStoreOptions
import quay.data.sync.QuayConnectionFactory
import quay.data.sync.SyncUploadRetryException
import kotlin.time.Instant

private const val TITLE = "01950000-0000-7000-8000-000000000101"
private const val VIDEO = "01950000-0000-7000-8000-000000000201"
private const val PROFILE = "01950000-0000-7000-8000-000000000001"

internal class Quay(val server: FakeQuay) {
    var token: String? = null
    val client = QuayApiClient(server.Url, { token })

    suspend fun signIn() {
        val login = client.auth.exchangeLoginCode(SessionInputBody(code = "c".repeat(43), codeVerifier = "v".repeat(43)))
        token = login.body().token
    }
}

internal suspend fun withQuay(body: suspend (Quay) -> Unit) {
    val base = System.AppContext.BaseDirectory
    val server = FakeQuay(System.IO.Path.Combine(base, "responses"), System.IO.Path.Combine(base, "requests.jsonl"))
    val quay = Quay(server)
    try {
        body(quay)
    } finally {
        quay.client.close()
        server.Dispose()
    }
}

fun main() {
    System.IO.File.Delete(System.IO.Path.Combine(System.AppContext.BaseDirectory, "requests.jsonl"))
    signInTests()
    browsingTests()
    progressTests()
    connectTests()
    tizenAuthTests()
    finish()
}

private fun signInTests() {
    test("signs a TV in by pairing") { _ ->
        withQuay { quay ->
            assertEquals("ok", quay.client.system.getLivez().body().status)
            val pairing = quay.client.auth.startPairing(StartPairingInputBody(deviceName = "Wohnzimmer Ä")).body()
            assertEquals("ABCD-EFGH", pairing.code)
            assertEquals(Instant.parse("2030-01-02T03:04:05.678Z"), pairing.expiresAt)

            val poll = PollPairingInputBody(pollToken = pairing.pollToken)
            assertEquals(PairingPollDTO.Status.PENDING, quay.client.auth.pollPairing(poll).body().status)
            val approved = quay.client.auth.pollPairing(poll).body()
            assertEquals(PairingPollDTO.Status.APPROVED, approved.status)
            assertEquals(null, quay.server.Last("pollPairing", "headers", "Authorization"), "public calls send no token")

            quay.token = checkNotNull(approved.session).token
            assertEquals("Alice Ö.", quay.client.auth.getMe().body().displayName)
            assertEquals("Bearer session-1", quay.server.Last("getMe", "headers", "Authorization"))
        }
    }

    // Quay has no refresh token: an expired session answers 401, and the app signs in again.
    test("an expired session answers 401, and requests carry the next one's token") { _ ->
        withQuay { quay ->
            quay.signIn()
            assertEquals(200, quay.client.auth.getMe().status)
            quay.server.ExpireSessions()
            val refused = quay.client.auth.getMe()
            assertEquals(401, refused.status)
            assertEquals(false, refused.success)

            quay.signIn()
            assertEquals(200, quay.client.auth.getMe().status)
            assertEquals("Bearer session-2", quay.server.Last("getMe", "headers", "Authorization"))
        }
    }

    test("gets a new sync token each time") { _ ->
        withQuay { quay ->
            quay.signIn()
            val tokens = List(2) { quay.client.auth.issueSyncToken().body() }
            assertEquals(listOf("sync-token-1", "sync-token-2"), tokens.map { it.token })
        }
    }
}

private fun browsingTests() {
    test("reads the home page") { _ ->
        withQuay { quay ->
            quay.signIn()
            val hero = quay.client.home.listHomeHero(lang = "de-AT").body().items
            assertEquals(listOf("Matrix", "Serie"), hero.map { it.name })
            assertEquals(listOf(120.0, 0.5), hero.map { it.previewStartSeconds })
            assertEquals(null, hero[1].titleId)
            assertEquals("Ein Hacker erfährt die Wahrheit – „Wach auf“.", hero[0].overview)
            assertEquals("de-AT", quay.server.Last("listHomeHero", "query", "lang"))

            val feed = quay.client.home.listHomeFeed(page = 1, lang = "de").body()
            assertEquals(2, feed.nextPage?.toInt())
            assertEquals(listOf("Im Trend" to 2, "Neu" to 0), feed.rows.map { it.title to it.items.size })
            assertEquals(6.45, feed.rows[0].items[1].voteAverage)
            assertEquals("1", quay.server.Last("listHomeFeed", "query", "page"))
        }
    }

    test("reads a title, its ratings and the library") { _ ->
        withQuay { quay ->
            quay.signIn()
            val title = quay.client.catalog.getTitle(TITLE).body()
            assertEquals("Überblick", title.overview.de)
            assertEquals(null, title.tagline.de)
            assertEquals(136, title.runtimeMinutes)
            assertEquals(83, quay.client.catalog.getTitleRatings(TITLE, lang = "de").body().rottenTomatoes)
            assertEquals(404, quay.client.catalog.getTitle(PROFILE).status)

            val library = quay.client.catalog.listTitles(available = true, cursor = "a+/= ä&b").body()
            assertEquals("next+/=", library.nextCursor)
            assertEquals("true", quay.server.Last("listTitles", "query", "available"))
            assertEquals("a+/= ä&b", quay.server.Last("listTitles", "query", "cursor"))
            assertEquals("50", quay.server.Last("listTitles", "query", "limit"))
            quay.client.catalog.listTitles(available = false)
            assertEquals("false", quay.server.Last("listTitles", "query", "available"))
        }
    }

    test("searches") { _ ->
        withQuay { quay ->
            quay.signIn()
            val found = quay.client.catalog.searchCatalog(q = "Größe & Maß + 1", lang = "de").body().items
            assertEquals(listOf(603), found.map { it.tmdbId })
            assertEquals("Größe & Maß + 1", quay.server.Last("searchCatalog", "query", "q"))
        }
    }
}

private suspend fun withProfile(quay: Quay, dir: String, rejected: (Int) -> Unit = {}, body: suspend (ActiveProfileHost) -> Unit) {
    val host = ActiveProfileHost()
    try {
        host.connectSession(
            QuayConnectionFactory(dir),
            QuaySessionConfig(
                serverBaseUrl = quay.server.Url,
                profileId = ProfileId(PROFILE),
                accessTokenProvider = { quay.token },
                syncEndpointProvider = { PowerSyncCredentials("https://sync.example.test", "token") },
                storeOptions = ProfileSyncStoreOptions(onRejectedTransaction = { _, status -> rejected(status) }),
            ),
        )
        body(host)
    } finally {
        host.close()
    }
}

private suspend fun ActiveProfileHost.save(position: Double, watched: Boolean = false) = progressRepository.saveProgress(
    profileId = ProfileId(PROFILE),
    titleId = TitleId(TITLE),
    episodeId = null,
    positionSeconds = position,
    durationSeconds = 8160.0,
    watched = watched,
    now = Instant.parse("2026-12-22T10:00:00Z"),
)

private fun progressTests() {
    test("reads and writes progress over the API") { _ ->
        withQuay { quay ->
            quay.signIn()
            val items = quay.client.progress.listProgress(since = Instant.parse("2026-12-22T09:00:00Z")).body().items
            assertEquals(listOf(true, false), items.map { it.watched })
            assertEquals("2026-12-22T09:00:00Z", quay.server.Last("listProgress", "query", "since"))
            val update = ProgressUpdateDTO(titleId = TITLE, positionSeconds = 61.0, durationSeconds = 8160.5, watched = true)
            assertEquals(204, quay.client.progress.putProgress(listOf(update)).status)
        }
    }

    test("uploads a sync transaction over the API") { _ ->
        withQuay { quay ->
            quay.signIn()
            val operation = SyncOperationDTO(
                id = PROFILE,
                op = SyncOperationDTO.Op.PUT,
                opId = VIDEO,
                table = "progress",
                data = buildJsonObject {
                    put("title_id", TITLE)
                    put("episode_id", JsonNull)
                    put("position_seconds", 90.0)
                    put("watched", 1)
                },
            )
            assertEquals(204, quay.client.sync.uploadSyncTransaction(UploadSyncInputBody(listOf(operation))).status)
            assertEquals(
                """{"operations":[{"id":"$PROFILE","op":"PUT","opId":"$VIDEO","table":"progress","data":""" +
                    """{"title_id":"$TITLE","episode_id":null,"position_seconds":90.0,"watched":1}}]}""",
                quay.server.Last("uploadSyncTransaction", "body", ""),
            )
        }
    }

    test("saves progress in the profile's database", DotKtBugs.X64_TYPESPEC) { dir ->
        withQuay { quay ->
            quay.signIn()
            withProfile(quay, dir) { host ->
                host.save(61.0)
                host.save(90.5, watched = true)
                val saved = host.progressRepository.watchProfileProgress(ProfileId(PROFILE)).first { it.isNotEmpty() }
                assertEquals(listOf(90.5 to true), saved.map { it.positionSeconds to it.watched })
            }
        }
    }

    test("uploads saved progress, and again after a failure", DotKtBugs.X64_TYPESPEC ?: DotKtBugs.NULLABLE_ELVIS) { dir ->
        withQuay { quay ->
            quay.signIn()
            withProfile(quay, dir) { host ->
                host.save(61.0)
                val store = checkNotNull(host.activeStore)
                quay.server.FailNext("uploadSyncTransaction", 503)
                val failure = assertFails { store.uploadPending() }
                if (failure !is SyncUploadRetryException) throw failure
                assertEquals(503, failure.statusCode)
                val refused = quay.server.Last("uploadSyncTransaction", "body", "")

                store.uploadPending()
                assertEquals(refused, quay.server.Last("uploadSyncTransaction", "body", ""), "the same operation again")
                assertEquals(2, quay.server.RequestCount("uploadSyncTransaction"))
                store.uploadPending()
                assertEquals(2, quay.server.RequestCount("uploadSyncTransaction"), "nothing left to upload")

                val saved = host.progressRepository.watchProfileProgress(ProfileId(PROFILE)).first { it.isNotEmpty() }
                assertEquals(listOf(61.0), saved.map { it.positionSeconds })
            }
        }
    }

    test("drops progress the server refuses for good", DotKtBugs.X64_TYPESPEC ?: DotKtBugs.NULLABLE_ELVIS) { dir ->
        withQuay { quay ->
            quay.signIn()
            val rejected = mutableListOf<Int>()
            withProfile(quay, dir, { rejected += it }) { host ->
                host.save(1.0)
                host.save(2.5, watched = true)
                quay.server.FailNext("uploadSyncTransaction", 422)
                checkNotNull(host.activeStore).uploadPending()
                assertEquals(listOf(422), rejected)
                assertEquals(2, quay.server.RequestCount("uploadSyncTransaction"))
            }
        }
    }
}

private val TV = ConnectIdentity(id = "tv", name = "Wohnzimmer & Küche", kind = ConnectDevice.Kind.TV, canPlay = false)

private fun connectTests() {
    test("follows the Connect socket until the server closes it") { _ ->
        withQuay { quay ->
            quay.signIn()
            val events = Channel<ConnectEvent>(Channel.UNLIMITED)
            coroutineScope {
                val stream = launch(Dispatchers.Default) { quay.client.connectEvents(TV) { events.send(it) } }
                assertEquals<ConnectEvent>(ConnectEvent.Online, events.receive())
                val processing = (events.receive() as ConnectEvent.Processing).videos.single()
                assertEquals(0.5, processing.progress)
                assertEquals(Instant.parse("2026-12-22T09:00:00Z"), processing.createdAt)
                val device = (events.receive() as ConnectEvent.Devices).devices.single()
                assertEquals(60.0, device.playback?.positionSeconds)
                assertEquals(false, device.playback?.paused)
                val play = (events.receive() as ConnectEvent.Command).command
                assertEquals(ConnectCommand.Action.PLAY, play.action)
                assertEquals(VIDEO, play.media?.videoId)
                assertEquals(90.0, (events.receive() as ConnectEvent.Command).command.positionSeconds)

                // Long enough for the server to ping several times.
                kotlinx.coroutines.delay(400)
                assertEquals(true, stream.isActive, "still connected")
                quay.server.CloseSockets()
                stream.join()
            }
            assertEquals("false", quay.server.Last("connectSocket", "query", "canPlay"))
            assertEquals("Wohnzimmer & Küche", quay.server.Last("connectSocket", "query", "name"))
        }
    }

    test("a refused Connect socket reports 401") { _ ->
        withQuay { quay ->
            quay.token = "expired"
            val failure = assertFails { quay.client.connectEvents(TV) {} }
            assertEquals(401, (failure as ConnectStreamException).status)
        }
    }

    test("leaves the Connect socket when cancelled, and connects again") { _ ->
        withQuay { quay ->
            quay.signIn()
            repeat(3) {
                val events = Channel<ConnectEvent>(Channel.UNLIMITED)
                coroutineScope {
                    val stream = launch(Dispatchers.Default) { quay.client.connectEvents(TV) { event -> events.send(event) } }
                    assertEquals<ConnectEvent>(ConnectEvent.Online, events.receive())
                    stream.cancelAndJoin()
                }
            }
            assertEquals(3, quay.server.RequestCount("connectSocket"))
        }
    }

    test("sends a Connect command") { _ ->
        withQuay { quay ->
            quay.signIn()
            val body = SendConnectCommandInputBody(action = SendConnectCommandInputBody.Action.SEEK, positionSeconds = 90.0)
            val sent = quay.client.connect.sendConnectCommand("Küche 1 + 2", body)
            assertEquals(202, sent.status)
            assertEquals("/v1/connect/devices/K%C3%BCche%201%20+%202/commands", quay.server.LastPath("sendConnectCommand"))
            assertEquals("command-1", sent.body().id)
        }
    }
}
