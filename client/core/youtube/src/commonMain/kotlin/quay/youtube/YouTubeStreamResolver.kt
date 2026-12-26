package quay.youtube

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** A YouTube video in a form a native player opens directly: an HLS master playlist, or a progressive MP4. */
data class YouTubeStream(val url: String, val hls: Boolean)

/** YouTube would not hand out a stream: the video is private, removed or age-restricted, or every client failed. */
class YouTubeUnavailableException(message: String) : Exception(message)

/**
 * Resolves a public YouTube video, such as a trailer, to a stream Quay's own player can play.
 *
 * It asks InnerTube, YouTube's internal API, for the video the way YouTube's visionOS app does, the approach
 * Metrolist and yt-dlp use: that client gets an HLS manifest with plain segment URLs, so nothing needs signature
 * deciphering, n-parameter rewriting or a PoToken. AVPlayer and ExoPlayer play the manifest as it is. When that
 * client is refused, an iOS Producer client gives a progressive 360p MP4 instead.
 *
 * The URLs only work from the address that asked for them, so the device that plays must resolve them itself.
 * The browser cannot: InnerTube refuses requests from other origins.
 */
class YouTubeStreamResolver(
    private val http: HttpClient = HttpClient { install(HttpTimeout) { requestTimeoutMillis = TIMEOUT_MS } },
    private val baseUrl: String = BASE_URL,
    private val clock: Clock = Clock.System,
) {
    private val visitorLock = Mutex()
    private var visitor: Pair<String, Instant>? = null

    /** The best stream for [videoId]: HLS where a client offers it, else a progressive MP4. */
    suspend fun resolve(videoId: String): YouTubeStream = resolve(videoId, preferProgressive = false)

    /** A player that rejected the HLS stream can try the progressive MP4 first on its next attempt. */
    suspend fun resolve(videoId: String, preferProgressive: Boolean): YouTubeStream {
        val failures = mutableListOf<String>()
        val clients = if (VIDEO_ID.matches(videoId)) {
            if (preferProgressive) CLIENTS.sortedByDescending { it.progressive } else CLIENTS
        } else {
            emptyList<InnerTubeClient>().also {
                failures += "not a YouTube video ID"
            }
        }
        for (client in clients) {
            val attempt = runCatching { resolveWith(client, videoId) }
            (attempt.exceptionOrNull() as? CancellationException)?.let { throw it }
            attempt.getOrNull()?.let { return it }
            failures += "${client.name}: ${attempt.exceptionOrNull()?.message ?: "no playable stream"}"
        }
        throw YouTubeUnavailableException(failures.joinToString("; "))
    }

    private suspend fun resolveWith(client: InnerTubeClient, videoId: String): YouTubeStream? {
        val visitorData = if (client.needsVisitor) visitorData() else null
        val response = http.post("$baseUrl/youtubei/v1/player?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            header("User-Agent", client.userAgent)
            header("Origin", BASE_URL)
            header("X-Youtube-Client-Name", client.id)
            header("X-Youtube-Client-Version", client.version)
            visitorData?.let { header("X-Goog-Visitor-Id", it) }
            setBody(playerRequest(client, videoId, visitorData).toString())
        }
        if (!response.status.isSuccess()) throw YouTubeUnavailableException("HTTP ${response.status.value}")
        val player = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        val status = player.path("playabilityStatus", "status")
        if (status != "OK") {
            // A refused visitor may have been flagged; the next attempt starts a fresh one.
            if (client.needsVisitor) visitorLock.withLock { visitor = null }
            throw YouTubeUnavailableException("playability $status")
        }
        val streaming = player["streamingData"] as? JsonObject ?: return null
        if (client.hls) {
            streaming.string("hlsManifestUrl")?.let { return YouTubeStream(it, hls = true) }
        }
        if (client.progressive) {
            val progressive = (streaming["formats"] as? JsonArray).orEmpty().map { it.jsonObject }.firstOrNull {
                it.string("url") != null && it.string("mimeType")?.startsWith("video/mp4") == true
            }
            progressive?.string("url")?.let { return YouTubeStream(it, hls = false) }
        }
        return null
    }

    /** A visitor ID from YouTube's service worker data; InnerTube treats player requests without one as a bot. */
    private suspend fun visitorData(): String = visitorLock.withLock {
        visitor?.takeIf { clock.now() < it.second }?.let { return it.first }
        val response = http.get("$baseUrl/sw.js_data") { header("User-Agent", WEB_USER_AGENT) }
        if (!response.status.isSuccess()) throw YouTubeUnavailableException("No visitor data")
        val data = parseVisitorData(response.bodyAsText()) ?: throw YouTubeUnavailableException("No visitor data")
        visitor = data to clock.now() + VISITOR_LIFETIME
        data
    }

    internal companion object {
        const val BASE_URL = "https://www.youtube.com"
        private const val TIMEOUT_MS = 15_000L
        private val VISITOR_LIFETIME = 6.hours
        private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

        /**
         * App builds YouTube currently serves without attestation. When YouTube retires one, update its version
         * here; Metrolist's InnerTubeX (`YouTubeClient.kt`) and yt-dlp track the same values.
         */
        val CLIENTS = listOf(
            InnerTubeClient(
                name = "VISIONOS",
                version = "1.02",
                id = "101",
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                    "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                device = "RealityDevice17,1",
                os = "visionOS" to "26.5.23O471",
                needsVisitor = true,
                hls = true,
            ),
            InnerTubeClient(
                name = "IOS_PRODUCER",
                version = "0.10",
                id = "92",
                userAgent = "com.google.ios.youtubeproducer/0.10 (iPhone16,2; U; CPU iOS 18_6_2 like Mac OS X;)",
                device = "iPhone16,2",
                os = "iPhone" to "18.6.2.22G100",
                progressive = true,
            ),
        )

        fun playerRequest(client: InnerTubeClient, videoId: String, visitorData: String?): JsonObject =
            buildJsonObject {
                putJsonObject("context") {
                    putJsonObject("client") {
                        put("clientName", client.name)
                        put("clientVersion", client.version)
                        put("userAgent", client.userAgent)
                        put("deviceMake", "Apple")
                        put("deviceModel", client.device)
                        put("osName", client.os.first)
                        put("osVersion", client.os.second)
                        put("hl", "en")
                        put("gl", "US")
                        visitorData?.let { put("visitorData", it) }
                    }
                }
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }

        /** Reads the ID at `[0][2][0][0][13]` of the JSON array that follows the anti-XSSI first line. */
        fun parseVisitorData(body: String): String? = runCatching {
            var node: JsonElement = Json.parseToJsonElement(body.substringAfter('\n'))
            for (index in listOf(0, 2, 0, 0, 13)) node = node.jsonArray[index]
            node.jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull()

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.path(first: String, second: String): String? =
            (this[first] as? JsonObject)?.string(second)
    }
}

/** One InnerTube client identity. */
internal data class InnerTubeClient(
    val name: String,
    val version: String,
    val id: String,
    val userAgent: String,
    val device: String,
    val os: Pair<String, String>,
    val needsVisitor: Boolean = false,
    val hls: Boolean = false,
    val progressive: Boolean = false,
)
