package quay.telemetry

import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** A picture of the app, [width] × [height] pixels, as WebP. */
internal class ReplayFrame(val webp: ByteArray, val width: Int, val height: Int) {
    /** The picture itself, as an address. Made here, so that the recorder's thread doesn't have to. */
    val url: String = "data:image/webp;base64," + Base64.encode(webp)
}

/** One piece of a replay, as Sentry takes it. */
internal class ReplaySegment(
    val replayId: String,
    val index: Int,
    val replayStartedMs: Long,
    val endedMs: Long,
    val events: List<JsonObject>,
)

/**
 * Session replays of the apps that Sentry has no recorder for: the Mac's and the Samsung TV's. A replay is what Sentry
 * records of a web page (rrweb events): one that is called [page] and holds one image, which each frame replaces, and
 * the pointer over it. Times are wall clock milliseconds. Not thread-safe: call it from one thread at a time.
 */
internal class ReplayRecorder(
    private val page: String,
    private val window: ReplayWindow = ReplayWindow(),
    private val send: (ReplaySegment) -> Unit,
) {
    private var replayId: String? = null
    private var startedMs = 0L
    private var index = 0
    private var events = mutableListOf<JsonObject>()
    private var segmentSinceMs = 0L
    private var frame: ReplayFrame? = null
    private var pointerMs = 0L

    /** The replay under way, whose ID the reports made meanwhile carry. */
    val currentId: String? get() = replayId

    /** The user did something; true when the replay recorded nothing just before, so a frame is due at once. */
    fun interaction(nowMs: Long): Boolean = when (window.interaction(nowMs)) {
        ReplayStep.CONTINUE -> false

        ReplayStep.RESUME -> true

        ReplayStep.START -> {
            flush(nowMs)
            replayId = newId()
            startedMs = nowMs
            index = 0
            frame = null
            true
        }
    }

    /** Whether to take a frame now; once the user has been idle for long enough, what was recorded is sent. */
    fun wantsFrame(nowMs: Long): Boolean {
        if (window.remainingMs(nowMs) != null) return true
        flush(nowMs)
        return false
    }

    fun frame(next: ReplayFrame, nowMs: Long) {
        if (replayId == null) return
        val last = frame
        frame = next
        when {
            last == null || last.width != next.width || last.height != next.height -> page(next, nowMs)

            // Nothing on screen changed.
            last.webp.contentEquals(next.webp) -> return

            else -> record(nowMs) {
                put("type", INCREMENTAL)
                putJsonObject("data") {
                    put("source", SOURCE_MUTATION)
                    putJsonArray("texts") {}
                    putJsonArray("removes") {}
                    putJsonArray("adds") {}
                    putJsonArray("attributes") {
                        addJsonObject {
                            put("id", IMAGE_ID)
                            putJsonObject("attributes") { put("src", next.url) }
                        }
                    }
                }
            }
        }
        if (nowMs - segmentSinceMs >= SEGMENT_MS) flush(nowMs)
    }

    /** The pointer is at [x], [y] of the last frame's pixels; [pressed] when it clicked there. */
    fun pointer(x: Float, y: Float, pressed: Boolean, nowMs: Long) {
        if (replayId == null || frame == null) return
        if (!pressed && nowMs - pointerMs < POINTER_MS) return
        pointerMs = nowMs
        record(nowMs) {
            put("type", INCREMENTAL)
            putJsonObject("data") {
                if (pressed) {
                    put("source", SOURCE_MOUSE_INTERACTION)
                    put("type", CLICK)
                    put("id", IMAGE_ID)
                    put("x", x.toInt())
                    put("y", y.toInt())
                } else {
                    put("source", SOURCE_MOUSE_MOVE)
                    putJsonArray("positions") {
                        addJsonObject {
                            put("x", x.toInt())
                            put("y", y.toInt())
                            put("id", IMAGE_ID)
                            put("timeOffset", 0)
                        }
                    }
                }
            }
        }
    }

    /** Sends what was recorded and not sent yet. */
    fun flush(nowMs: Long) {
        val id = replayId ?: return
        if (events.isEmpty()) return
        send(ReplaySegment(id, index++, startedMs, nowMs, events))
        events = mutableListOf()
    }

    /** A page of [first]'s size that shows it. */
    private fun page(first: ReplayFrame, nowMs: Long) {
        record(nowMs) {
            put("type", META)
            putJsonObject("data") {
                put("href", page)
                put("width", first.width)
                put("height", first.height)
            }
        }
        record(nowMs) {
            put("type", FULL_SNAPSHOT)
            putJsonObject("data") {
                putJsonObject("initialOffset") {
                    put("top", 0)
                    put("left", 0)
                }
                putJsonObject("node") {
                    put("type", 0)
                    put("id", 1)
                    putJsonArray("childNodes") {
                        addJsonObject {
                            put("type", 1)
                            put("name", "html")
                            put("publicId", "")
                            put("systemId", "")
                            put("id", 2)
                        }
                        element("html", 3) {
                            element("head", 4)
                            element("body", 5, "style" to "margin:0;background:#000") {
                                element("img", IMAGE_ID, "src" to first.url, "style" to "display:block;width:100%")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun record(nowMs: Long, event: JsonObjectBuilder.() -> Unit) {
        if (events.isEmpty()) segmentSinceMs = nowMs
        events += buildJsonObject {
            put("timestamp", nowMs)
            event()
        }
    }

    // rrweb's names for its events, sources and nodes.
    private companion object {
        const val FULL_SNAPSHOT = 2
        const val INCREMENTAL = 3
        const val META = 4
        const val SOURCE_MUTATION = 0
        const val SOURCE_MOUSE_MOVE = 1
        const val SOURCE_MOUSE_INTERACTION = 2
        const val CLICK = 2
        const val IMAGE_ID = 6

        const val SEGMENT_MS = 5_000L
        const val POINTER_MS = 100L

        @OptIn(ExperimentalUuidApi::class)
        fun newId(): String = Uuid.random().toHexString()

        fun JsonArrayBuilder.element(
            tag: String,
            id: Int,
            vararg attributes: Pair<String, String>,
            children: JsonArrayBuilder.() -> Unit = {},
        ) {
            addJsonObject {
                put("type", 2)
                put("tagName", tag)
                put("id", id)
                putJsonObject("attributes") { attributes.forEach { (name, value) -> put(name, value) } }
                put("childNodes", buildJsonArray(children))
            }
        }
    }
}
