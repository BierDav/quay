package quay.desktop.airplay

import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * An authenticated, encrypted control connection to one receiver.
 *
 * [play] sets up an AirPlay 2 session on it the first time (RTSP SETUP with an NTP timing responder and the event
 * channel, RECORD, and a /feedback every 2 seconds, as pyatv does) and then hands the receiver the URL with POST /play.
 * The other calls are single requests. Every call waits for the one before; each read times out after 10 seconds, and
 * an [IOException] means the receiver is gone or dropped the connection: [close] this one and [open] another.
 *
 * A receiver that only plays AirPlay video v2 ([AirPlayReceiver.queuesVideo], TVs such as Samsung's and LG's) has no
 * /play: the URL goes into its play queue through commands on a remote control stream (stream type 130, `POST
 * /command`), as macOS sends them from Safari, and it answers and reports playback with commands on the event
 * channel. Such a receiver takes no seek command (Samsung's ignore all there are): to go elsewhere in the video, or on
 * to another one, the session queues it from there and takes what played out of the queue, which moves the receiver
 * on to it.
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

    /** The remote control stream that takes commands, on a receiver that queues video; null until [play] sets it up. */
    @Volatile
    private var commandStream: Int? = null

    /** The receiver's answers to `playbackInfo` requests, by message ID, until they come. */
    private val replies = ConcurrentHashMap<Long, CompletableDeferred<Map<String, Any?>>>()
    private val messageIds = AtomicLong()

    /** Whether what the receiver queued ended there (played out, failed, or stopped). */
    @Volatile
    private var ended = false

    /** What a receiver that queues video plays: the queue item's UUID and its URL, to queue it again elsewhere. */
    @Volatile
    private var queued: Pair<String, String>? = null

    /** Whether [pause] paused it, so a seek on a receiver that queues video keeps it paused. */
    @Volatile
    private var paused = false

    /** Counts what a receiver that queues video was given to play, telling apart answers about what played before. */
    private val revision = AtomicLong()

    /** What a receiver that queues video last said it plays. */
    @Volatile
    private var known: AirPlayStatus? = null

    /**
     * Where a seek left a paused receiver that queues video. It loads the item it queued only once it plays, and says
     * nothing until then: so this stands in for what it plays.
     */
    @Volatile
    private var held: AirPlayStatus? = null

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
        if (receiver.queuesVideo) return queue(url, startSeconds)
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

    /** Queues [url] at [startSeconds] on a receiver that only plays AirPlay video v2, and plays it. */
    private suspend fun queue(url: String, startSeconds: Double) {
        request { connection ->
            if (stream == null) stream = setUpStream(connection)
            val id = commandStream ?: setUpCommandStream(connection).also { commandStream = it }
            replace(connection, id, url, startSeconds)
            // Pause at its end rather than go on to whatever else is queued, as macOS does.
            command(connection, id, mapOf("type" to "setProperty", "property" to "actionAtItemEnd", "value" to 1))
            command(connection, id, mapOf("type" to "setRate", "rate" to 1.0))
            paused = false
        }
    }

    /**
     * Queues [url] from [startSeconds] and takes what played before out of the queue, which moves the receiver on to
     * it: how a receiver that queues video goes elsewhere.
     */
    private fun replace(connection: AirPlayConnection, streamId: Int, url: String, startSeconds: Double) {
        val item = queueItem(url, startSeconds)
        val before = queued
        ended = false
        synchronized(revision) {
            held = null
            revision.incrementAndGet()
        }
        command(connection, streamId, mapOf("type" to "insertPlayQueueItem", "item" to item))
        queued = item.getValue("uuid") as String to url
        before?.let { (uuid, _) ->
            command(connection, streamId, mapOf("type" to "removePlayQueueItem", "item" to mapOf("uuid" to uuid)))
        }
    }

    /** What the receiver plays now; null when nothing is loaded or it ended. */
    suspend fun status(): AirPlayStatus? {
        if (receiver.queuesVideo) return queuedStatus()
        return playbackInfo()
    }

    /**
     * Asks a receiver that queues video what it plays; its answer comes on the event channel. A connection that broke
     * throws, while an unanswered question is null.
     */
    private suspend fun queuedStatus(): AirPlayStatus? {
        val id = commandStream?.takeUnless { ended } ?: return null
        val messageId = messageIds.incrementAndGet()
        val reply = CompletableDeferred<Map<String, Any?>>()
        replies[messageId] = reply
        val asked = revision.get()
        try {
            request { command(it, id, mapOf("type" to "playbackInfo", "kind" to "request", "messageID" to messageId)) }
            // It says nothing while it moves on to another queue item: nothing loaded, for now.
            val answer = withTimeoutOrNull(REPLY_TIMEOUT) { reply.await() } ?: return held
            if (ended) return null
            @Suppress("UNCHECKED_CAST")
            val status = parseQueuedStatus(answer["info"] as? Map<String, Any?>)
            return synchronized(revision) {
                when {
                    // A seek or new video since it was asked: the answer is about what played before.
                    revision.get() != asked -> held

                    status == null -> held

                    else -> status.also {
                        held = null
                        known = it
                    }
                }
            }
        } finally {
            replies.remove(messageId)
        }
    }

    /** What a receiver that queues video says on the event channel: answers, and how playback goes. */
    private fun onReceiverCommand(command: Map<String, Any?>) {
        val type = command["type"]
        val name = command["name"]
        when {
            type == "playbackInfo" && command["kind"] == "response" ->
                (command["messageID"] as? Number)?.toLong()?.let { replies[it]?.complete(command) }

            type == "notification" && (name == "itemPlayedToEnd" || name == "itemFailedToPlayToEnd") -> ended = true

            type == "playbackState" && name == "stopped" -> ended = true
        }
    }

    private suspend fun playbackInfo(): AirPlayStatus? = request { connection ->
        val response = connection.http("GET", "/playback-info")
        if (response.status !in 200..299) return@request null
        parseStatus(response.plist())
    }

    /** Pauses playback. */
    suspend fun pause() {
        request { connection ->
            val id = commandStream
            if (id != null) {
                command(connection, id, mapOf("type" to "setRate", "rate" to 0.0))
            } else {
                control(connection, "/rate?value=0.000000")
            }
            paused = true
        }
    }

    /** Resumes playback. */
    suspend fun resume() {
        request { connection ->
            val id = commandStream
            if (id != null) {
                command(connection, id, mapOf("type" to "setRate", "rate" to 1.0))
            } else {
                control(connection, "/rate?value=1.000000")
            }
            paused = false
        }
    }

    /** Jumps to [seconds] from the start; a receiver that queues video plays it again from there (see above). */
    suspend fun seek(seconds: Double) {
        request { connection ->
            val id = commandStream
            val playing = queued
            if (id != null && playing != null) {
                replace(connection, id, playing.second, seconds)
                if (paused) {
                    command(connection, id, mapOf("type" to "setRate", "rate" to 0.0))
                    held = AirPlayStatus(seconds, known?.durationSeconds ?: 0.0, playing = false)
                }
            } else {
                control(connection, "/scrub?position=" + String.format(Locale.ROOT, "%.6f", seconds))
            }
        }
    }

    /** Ends playback on the receiver (best effort) and the AirPlay session [play] set up. */
    suspend fun stop() {
        request { connection ->
            val id = commandStream
            val item = queued
            if (id == null || item == null) {
                bestEffortHttp(connection, "POST", "/stop")
            } else {
                // A receiver that queues video leaves /stop unanswered; taking what it plays out of the queue ends it.
                try {
                    command(
                        connection,
                        id,
                        mapOf("type" to "removePlayQueueItem", "item" to mapOf("uuid" to item.first)),
                    )
                } catch (_: IOException) {
                    // Best effort: closing the session ends it too.
                }
                queued = null
                ended = true
            }
            stream?.let { current ->
                // Samsung's answer no TEARDOWN once the queue is empty; [close] then ends the session all the same.
                if (id == null) {
                    try {
                        connection.rtsp("TEARDOWN")
                    } catch (_: IOException) {
                        // Best effort: the helpers go either way.
                    }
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
            if (eventPort > 0) {
                events = EventChannel.connect(scope, connection.remoteAddress, eventPort, secret, ::onReceiverCommand)
            }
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

    /** Sets up the remote control stream a receiver that queues video takes its commands on; its stream ID. */
    private fun setUpCommandStream(connection: AirPlayConnection): Int {
        val body = mapOf(
            "streams" to listOf(
                linkedMapOf(
                    "type" to REMOTE_CONTROL_STREAM,
                    "controlType" to 1,
                    "channelID" to "${receiver.id}-RCS-2",
                    "clientUUID" to UUID.randomUUID().toString().uppercase(),
                    "clientTypeUUID" to VIDEO_CLIENT_TYPE,
                ),
            ),
        )
        val answer = connection.rtsp(
            "SETUP",
            body = BinaryPlist.encode(body),
            headers = listOf("Content-Type" to PLIST_TYPE),
        )
            .requireOk("SETUP of its remote control stream")
        val streams = answer.plist()?.get("streams") as? List<*>
        return ((streams?.firstOrNull() as? Map<*, *>)?.get("streamID") as? Number)?.toInt()
            ?: throw IOException("${receiver.name} gave no remote control stream")
    }

    /** Sends [command] on the remote control stream [streamId]: a binary property list inside `params.data`. */
    private fun command(connection: AirPlayConnection, streamId: Int, command: Map<String, Any?>) {
        val body = BinaryPlist.encode(mapOf("params" to mapOf("data" to BinaryPlist.encode(command))))
        connection.rtsp(
            "POST",
            "/command",
            body,
            listOf("Content-Type" to PLIST_TYPE, "X-Apple-StreamID" to streamId.toString()),
        ).requireOk("${command["type"]}")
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

        /** The stream type of a remote control stream, which takes a video v2 receiver's commands. */
        private const val REMOTE_CONTROL_STREAM = 130

        /** The client type macOS names for video it sends this way. */
        private const val VIDEO_CLIENT_TYPE = "A6B27562-B43A-4F2D-B75F-82391E250194"

        /** How long a receiver that queues video may take to say what it plays. */
        private val REPLY_TIMEOUT = 3.seconds

        /** A time a receiver takes as "none". */
        private val INVALID_TIME = mapOf("flags" to 0, "value" to 0, "epoch" to 0, "timescale" to 0)

        /** The play queue item for [url] from [startSeconds], as macOS sends one for HLS. */
        internal fun queueItem(url: String, startSeconds: Double): Map<String, Any?> = buildMap {
            put("uuid", UUID.randomUUID().toString().uppercase())
            put("Content-Location", url)
            // HLS must be "streaming" here; as "file" a playlist may never start.
            put("mediaType", "streaming")
            put("timeToPausePlayback", INVALID_TIME)
            put("timeToPauseBuffering", INVALID_TIME)
            if (startSeconds > 0) {
                put(
                    "Start-Position",
                    mapOf("flags" to 1, "value" to (startSeconds * NANOS).toLong(), "epoch" to 0, "timescale" to NANOS),
                )
            }
            put("playbackRestrictions", 0)
            put("referenceRestrictions", 3)
            put("supportsIntegratedTimeline", false)
            put("allowedCommonMediaClientDataKeys", 0)
            put("snapTimeToPausePlayback", false)
            put("clientBundleID", "io.github.bierdav.quay")
        }

        private const val NANOS = 1_000_000_000

        /**
         * Reads what a receiver that queues video answered to `playbackInfo` ([info]); null when nothing is loaded.
         * Its times are dictionaries of `value` over `timescale`.
         */
        internal fun parseQueuedStatus(info: Map<String, Any?>?): AirPlayStatus? {
            if (info == null || info["playbackState"] == "stopped") return null
            val duration = seconds(info["duration"]) ?: return null
            return AirPlayStatus(
                positionSeconds = seconds(info["position"]) ?: 0.0,
                durationSeconds = duration,
                playing = ((info["rate"] as? Number)?.toDouble() ?: 0.0) > 0.0,
            )
        }

        /** A receiver's time, in seconds; null for one it marks as not valid. */
        private fun seconds(time: Any?): Double? {
            val map = time as? Map<*, *> ?: return null
            val flags = (map["flags"] as? Number)?.toLong() ?: 0
            val timescale = (map["timescale"] as? Number)?.toDouble() ?: 0.0
            val value = (map["value"] as? Number)?.toDouble() ?: return null
            return if (flags and 1L == 0L || timescale <= 0.0) null else value / timescale
        }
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
