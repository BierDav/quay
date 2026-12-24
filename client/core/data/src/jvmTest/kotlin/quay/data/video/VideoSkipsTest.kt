package quay.data.video

import app.cash.turbine.test
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import quay.data.model.MarkerKind
import quay.data.sync.ProfileSyncStore
import quay.data.withStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The skips of a video: read from its synced markers, and set, removed and contributed through the server. */
class VideoSkipsTest {
    private val requests = CopyOnWriteArrayList<String>()

    /** What the server answers next; the client config says it contributes skips. */
    private var status = HttpStatusCode.NoContent
    private var body = ""

    @Test
    fun `a video's skips come from its synced markers, in order`() = withStore { store ->
        assertEquals(emptyList(), store.skips.of(VIDEO).first())
        store.sync(VIDEO, "outro", 1_200.0, 1_290.0, "skipdb")
        store.sync(VIDEO, "intro", 30.5, 90.25, "manual")
        store.sync("another", "intro", 1.0, 2.0, "skipdb")
        assertEquals(
            listOf(
                VideoSkip(MarkerKind.INTRO, 30_500, 90_250, manual = true),
                VideoSkip(MarkerKind.OUTRO, 1_200_000, 1_290_000, manual = false),
            ),
            store.skips.of(VIDEO).first(),
        )
    }

    @Test
    fun `a skip set here counts at once, until sync brings something newer`() = withStore { store ->
        val recap = VideoSkip(MarkerKind.RECAP, 0, 42_500, manual = false)
        store.skips.of(VIDEO).test {
            assertEquals(emptyList(), awaitItem())
            assertTrue(store.skips.save(VIDEO, recap))
            assertEquals(listOf(recap.copy(manual = true)), awaitItem(), "at once, before sync brings it back")
            assertEquals(
                listOf("""PUT /v1/videos/$VIDEO/markers/recap {"endSeconds":42.5,"startSeconds":0.0}"""),
                requests,
            )
            store.sync(VIDEO, "recap", 0.0, 50.0, "manual")
            assertEquals(listOf(recap.copy(endMs = 50_000, manual = true)), awaitItem(), "another device's later one")
            store.powerSync.execute("DELETE FROM markers WHERE video_id = ?", listOf(VIDEO))
            assertEquals(emptyList(), awaitItem(), "which it then removed")
        }
    }

    @Test
    fun `a removed skip is gone at once, and SkipDB's comes back with sync`() = withStore { store ->
        store.sync(VIDEO, "intro", 10.0, 40.0, "manual")
        store.skips.of(VIDEO).test {
            assertEquals(1, awaitItem().size)
            assertTrue(store.skips.remove(VIDEO, MarkerKind.INTRO))
            assertEquals(emptyList(), awaitItem())
            assertEquals(listOf("DELETE /v1/videos/$VIDEO/markers/intro "), requests)
            store.sync(VIDEO, "intro", 11.0, 41.0, "skipdb")
            assertEquals(listOf(VideoSkip(MarkerKind.INTRO, 11_000, 41_000, manual = false)), awaitItem())
        }
    }

    @Test
    fun `a skip the server did not take changes nothing`() = withStore { store ->
        store.sync(VIDEO, "intro", 10.0, 40.0, "skipdb")
        status = HttpStatusCode.ServiceUnavailable
        assertFalse(store.skips.save(VIDEO, VideoSkip(MarkerKind.INTRO, 0, 5_000, manual = true)))
        assertFalse(store.skips.remove(VIDEO, MarkerKind.INTRO))
        assertEquals(10_000, store.skips.of(VIDEO).first().single().startMs)
    }

    @Test
    fun `a contribution is accepted, waits for approval, or is refused with SkipDB's reason`() = withStore { store ->
        status = HttpStatusCode.OK
        body = """{"status":"approved"}"""
        assertEquals(SkipContribution.Accepted(pending = false), store.skips.contribute(VIDEO, MarkerKind.OUTRO))
        assertEquals(listOf("POST /v1/videos/$VIDEO/markers/outro/contribution "), requests)
        body = """{"status":"pending"}"""
        assertEquals(SkipContribution.Accepted(pending = true), store.skips.contribute(VIDEO, MarkerKind.OUTRO))
        status = HttpStatusCode.UnprocessableEntity
        body = """{"status":422,"detail":"This segment was already submitted"}"""
        assertEquals(
            SkipContribution.Refused("This segment was already submitted"),
            store.skips.contribute(VIDEO, MarkerKind.OUTRO),
        )
        status = HttpStatusCode.BadGateway
        body = "<html>not Quay</html>"
        assertEquals(SkipContribution.Refused(null), store.skips.contribute(VIDEO, MarkerKind.OUTRO))
    }

    @Test
    fun `whether skips can be contributed is the server's to say`() = withStore { store ->
        status = HttpStatusCode.OK
        body = """{"version":"1.2.3","skipContributions":true}"""
        assertTrue(store.skips.canContribute())
        body = """{"version":"1.2.3"}"""
        assertFalse(store.skips.canContribute(), "a server without a SkipDB key, or from before there was one")
        status = HttpStatusCode.NotFound
        assertFalse(store.skips.canContribute())
    }

    @Test
    fun `the usual length is the nearest other episode's`() = withStore { store ->
        val db = store.powerSync
        db.execute("INSERT INTO seasons (id, title_id, number) VALUES ('s1', 'show', 1), ('s2', 'show', 2)")
        for ((season, number) in listOf(1 to 9, 2 to 1, 2 to 2, 2 to 5)) {
            val id = "s${season}e$number"
            db.execute(
                "INSERT INTO episodes (id, season_id, title_id, number, name) VALUES (?, ?, 'show', ?, '{}')",
                listOf(id, "s$season", number.toLong()),
            )
            db.execute(
                "INSERT INTO videos (id, title_id, episode_id, state) VALUES (?, 'show', ?, 'ready')",
                listOf("video-$id", id),
            )
        }
        assertNull(store.skips.usualLengthMs("video-s2e2", MarkerKind.INTRO), "no other episode has one")
        store.sync("video-s1e9", "intro", 0.0, 60.0, "skipdb")
        assertEquals(60_000, store.skips.usualLengthMs("video-s2e2", MarkerKind.INTRO), "better than none")
        store.sync("video-s2e5", "intro", 100.0, 189.5, "skipdb")
        assertEquals(89_500, store.skips.usualLengthMs("video-s2e2", MarkerKind.INTRO), "its own season's")
        store.sync("video-s2e2", "intro", 0.0, 5.0, "manual")
        store.sync("video-s2e1", "outro", 0.0, 7.0, "manual")
        assertEquals(
            89_500,
            store.skips.usualLengthMs("video-s2e2", MarkerKind.INTRO),
            "neither its own nor a credits'",
        )
        store.sync("video-s2e1", "intro", 20.0, 110.0, "manual")
        assertEquals(90_000, store.skips.usualLengthMs("video-s2e2", MarkerKind.INTRO), "the episode before it")
    }

    private var revision = 0

    private suspend fun ProfileSyncStore.sync(video: String, kind: String, start: Double, end: Double, source: String) =
        powerSync.execute(
            "INSERT OR REPLACE INTO markers (id, video_id, kind, start_seconds, end_seconds, source, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf("$video-$kind", video, kind, start, end, source, "2026-12-23 01:00:0${revision++}+00"),
        )

    private fun withStore(block: suspend (ProfileSyncStore) -> Unit) = withStore(
        server = { request ->
            if (request.url.encodedPath != "/v1/client-config") {
                val sent = (request.body as? TextContent)?.text.orEmpty()
                requests += "${request.method.value} ${request.url.encodedPath} $sent"
            }
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        },
        block,
    )

    private companion object {
        const val VIDEO = "0195a000-0000-7000-8000-000000000002"
    }
}
