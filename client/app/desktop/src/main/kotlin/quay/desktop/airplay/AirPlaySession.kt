package quay.desktop.airplay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

/**
 * An authenticated, encrypted control connection to one receiver.
 *
 * [play] sets up an AirPlay 2 session on it the first time (RTSP SETUP with an NTP timing responder and the event
 * channel, RECORD, and a /feedback every 2 seconds, as pyatv does) and then hands the receiver the URL with POST /play.
 * The other calls are single requests. Every call waits for the one before; each read times out after 10 seconds, and
 * an [IOException] means the receiver is gone or dropped the connection: [close] this one and [open] another.
 *
 * Closing only drops the connections; call [stop] first to end playback on the receiver.
 */
class AirPlaySession private constructor(
    private val receiver: AirPlayReceiver,
    private val connection: AirPlayConnection,
    private val secret: ByteArray,
) : Closeable {
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val sessionUuid = UUID.randomUUID().toString()

    @Volatile
    private var stream: Stream? = null

    /** What [play] set up on the receiver: helpers to drop when it ends. */
    private class Stream(val timing: TimingResponder, val events: EventChannel?, val feedback: Job) : Closeable {
        override fun close() {
            feedback.cancel()
            events?.close()
            timing.close()
        }
    }

    /** Plays the video at [url] (an HLS playlist the receiver can reach) from [startSeconds] on. */
    suspend fun play(url: String, startSeconds: Double) {
        request { connection ->
            if (stream == null) stream = setUpStream(connection)
            val body = BinaryPlist.encode(playBody(url, startSeconds))
            var response = connection.http("POST", "/play", body, PLAY_HEADERS + ("X-Apple-Session-ID" to sessionUuid))
            if (response.status == 500) {
                // Receivers now and then fail a /play they take on the second try.
                delay(1.seconds)
                response = connection.http("POST", "/play", body, PLAY_HEADERS + ("X-Apple-Session-ID" to sessionUuid))
            }
            response.requireOk("/play")
            // As iOS does; Samsung TVs answer setProperty with 501, so none of these may fail playback.
            bestEffort(connection, "PUT", "/setProperty?isInterestedInDateRange", mapOf("value" to true))
            bestEffort(connection, "PUT", "/setProperty?actionAtItemEnd", mapOf("value" to 0))
            bestEffort(connection, "POST", "/rate?value=1.000000")
            bestEffort(connection, "PUT", "/setProperty?forwardEndTime", mapOf("value" to EMPTY_TIME))
            bestEffort(connection, "PUT", "/setProperty?reverseEndTime", mapOf("value" to EMPTY_TIME))
        }
    }

    /** What the receiver plays now; null when nothing is loaded or it ended. */
    suspend fun status(): AirPlayStatus? = request { connection ->
        val response = connection.http("GET", "/playback-info")
        if (response.status !in 200..299) return@request null
        parseStatus(response.plist())
    }

    /** Pauses playback. */
    suspend fun pause() {
        request { control(it, "/rate?value=0.000000") }
    }

    /** Resumes playback. */
    suspend fun resume() {
        request { control(it, "/rate?value=1.000000") }
    }

    /** Jumps to [seconds] from the start. */
    suspend fun seek(seconds: Double) {
        request { control(it, "/scrub?position=" + String.format(Locale.ROOT, "%.6f", seconds)) }
    }

    /** Ends playback on the receiver (best effort) and the AirPlay session [play] set up. */
    suspend fun stop() {
        request { connection ->
            bestEffortHttp(connection, "POST", "/stop")
            stream?.let { current ->
                try {
                    connection.rtsp("TEARDOWN")
                } catch (_: IOException) {
                    // Best effort: the helpers go either way.
                }
                current.close()
                stream = null
            }
        }
    }

    /** Drops the connection and everything [play] set up; safe to call more than once. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        stream?.close()
        stream = null
        connection.close()
    }

    /** Runs [block] on the connection once the calls before are done (internal for tests and probes). */
    internal suspend fun <T> request(block: suspend (AirPlayConnection) -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            if (closed.get()) throw IOException("AirPlay session to ${receiver.name} is closed")
            block(connection)
        }
    }

    private suspend fun setUpStream(connection: AirPlayConnection): Stream {
        val timing = TimingResponder(scope, connection.localAddress)
        var events: EventChannel? = null
        try {
            val setup = connection.rtsp(
                "SETUP",
                body = BinaryPlist.encode(setupBody(timing.port)),
                headers = listOf("Content-Type" to PLIST_TYPE),
            ).requireOk("SETUP")
            val eventPort = (setup.plist()?.get("eventPort") as? Number)?.toInt() ?: 0
            if (eventPort > 0) events = EventChannel.connect(scope, connection.remoteAddress, eventPort, secret)
            connection.rtsp("RECORD").requireOk("RECORD")
        } catch (e: IOException) {
            events?.close()
            timing.close()
            throw e
        }
        val feedback = scope.launch {
            while (isActive) {
                delay(FEEDBACK_INTERVAL)
                try {
                    request { it.rtsp("POST", "/feedback") }
                } catch (_: IOException) {
                    // Feedback only keeps the session alive; a real problem shows on the next call.
                }
            }
        }
        return Stream(timing, events, feedback)
    }

    private fun AirPlayMessage.requireOk(what: String): AirPlayMessage {
        if (status !in 200..299) throw IOException("${receiver.name} refused $what (${start.substringAfter(' ')})")
        return this
    }

    /** POST [path] over RTSP, then over HTTP if the receiver does not take it that way; throws when neither works. */
    private fun control(connection: AirPlayConnection, path: String) {
        var response = connection.rtsp("POST", path)
        if (response.status in RETRY_AS_HTTP) response = connection.http("POST", path)
        response.requireOk(path)
    }

    private fun bestEffort(connection: AirPlayConnection, method: String, path: String, body: Any? = null) {
        val bytes = body?.let(BinaryPlist::encode) ?: ByteArray(0)
        val headers = if (body != null) listOf("Content-Type" to PLIST_TYPE) else emptyList()
        try {
            val response = connection.rtsp(method, path, bytes, headers)
            if (response.status in RETRY_AS_HTTP) connection.http(method, path, bytes, headers)
        } catch (_: IOException) {
            // Best effort: what matters is that /play went through.
        }
    }

    private fun bestEffortHttp(connection: AirPlayConnection, method: String, path: String) {
        try {
            connection.http(method, path)
        } catch (_: IOException) {
            // Best effort, as for the extras around /play.
        }
    }

    private fun setupBody(timingPort: Int): Map<String, Any?> = linkedMapOf(
        "deviceID" to SENDER_ID,
        "sessionUUID" to sessionUuid.uppercase(),
        "timingPort" to timingPort,
        "timingProtocol" to "NTP",
        "isMultiSelectAirPlay" to true,
        "groupContainsGroupLeader" to false,
        "macAddress" to SENDER_ID,
        "model" to "iPhone14,3",
        "name" to "Quay",
        "osBuildVersion" to "20F66",
        "osName" to "iPhone OS",
        "osVersion" to "16.5",
        "senderSupportsRelay" to false,
        "sourceVersion" to "690.7.1",
        "statsCollectionEnabled" to false,
    )

    private fun playBody(url: String, startSeconds: Double): Map<String, Any?> = linkedMapOf(
        "Content-Location" to url,
        "Start-Position-Seconds" to startSeconds,
        "uuid" to UUID.randomUUID().toString(),
        "streamType" to 1,
        "mediaType" to "file",
        "mightSupportStorePastisKeyRequests" to true,
        "playbackRestrictions" to 0,
        "volume" to 1.0,
        "referenceRestrictions" to 3,
        "SenderMACAddress" to SENDER_ID,
        "model" to "iPhone14,3",
        "clientBundleID" to "io.github.bierdav.quay",
        "clientProcName" to "Quay",
        "osBuildVersion" to "20G1116",
        "rate" to 1.0,
    )

    companion object {
        private const val PLIST_TYPE = "application/x-apple-binary-plist"
        private const val SENDER_ID = "AA:BB:CC:DD:EE:FF"
        private val FEEDBACK_INTERVAL = 2.seconds
        private val RETRY_AS_HTTP = setOf(404, 405, 501)
        private val EMPTY_TIME = mapOf("flags" to 0, "value" to 0, "epoch" to 0, "timescale" to 0)
        private val PLAY_HEADERS = listOf(
            "User-Agent" to AirPlayConnection.USER_AGENT,
            "Content-Type" to PLIST_TYPE,
            "X-Apple-ProtocolVersion" to "1",
            "X-Apple-Stream-ID" to "1",
        )

        /**
         * Opens a session: pair-verify with the pairing [store] keeps for [receiver], else transient pairing. Throws
         * [AirPlayPairingRequired] when neither is accepted (pair with [AirPlayPinPairing] then). Never makes the
         * receiver show a code.
         */
        suspend fun open(receiver: AirPlayReceiver, store: AirPlayCredentialStore): AirPlaySession =
            withContext(Dispatchers.IO) {
                HapCredentials.parse(store.load(receiver.id))?.let { credentials ->
                    val connection = AirPlayConnection.connect(receiver.host, receiver.port)
                    try {
                        val secret = HapPairing.verify(connection, credentials)
                        HapPairing.encryptControl(connection, secret)
                        return@withContext AirPlaySession(receiver, connection, secret)
                    } catch (_: IOException) {
                        // The receiver may have forgotten the pairing; transient pairing may still do.
                        connection.close()
                    }
                }
                val connection = AirPlayConnection.connect(receiver.host, receiver.port)
                try {
                    val secret = HapPairing.transient(connection)
                    HapPairing.encryptControl(connection, secret)
                    AirPlaySession(receiver, connection, secret)
                } catch (e: HapPairingRefused) {
                    connection.close()
                    throw AirPlayPairingRequired("${receiver.name} wants the code it shows: ${e.message}").apply {
                        initCause(e)
                    }
                } catch (e: IOException) {
                    connection.close()
                    throw e
                }
            }

        /** Reads a /playback-info dictionary; null when nothing is loaded. */
        internal fun parseStatus(info: Map<String, Any?>?): AirPlayStatus? {
            if (info == null) return null
            (info["error"] as? Map<*, *>)?.let { error ->
                throw AirPlayPlaybackError(
                    "Receiver could not play it: ${error["domain"] ?: "unknown domain"} ${error["code"] ?: ""}".trim(),
                )
            }
            val duration = (info["duration"] as? Number)?.toDouble() ?: return null
            return AirPlayStatus(
                positionSeconds = (info["position"] as? Number)?.toDouble() ?: 0.0,
                durationSeconds = duration,
                playing = ((info["rate"] as? Number)?.toDouble() ?: 0.0) > 0.0,
            )
        }
    }
}
