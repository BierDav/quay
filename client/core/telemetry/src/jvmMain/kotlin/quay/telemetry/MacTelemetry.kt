package quay.telemetry

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntSize
import io.sentry.IScopes
import io.sentry.Sentry
import io.sentry.SentryOptions
import io.sentry.protocol.SentryId
import io.sentry.protocol.User
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.ByteArrayInputStream
import java.util.prefs.Preferences

/**
 * Telemetry of the Mac app: [setup] starts it, and its window's content is wrapped in [Recorded] for the replays.
 *
 * Replays are off unless [replays] is set (`-Dquay.replays=true`). Their pictures draw the window's layers a second
 * time, without the GPU, which crashes Skia (skiko 0.156.1), and Quay with it, in a layer with an image filter: most
 * likely the blur under the navigation rail.
 */
class MacTelemetry(
    preferences: Preferences,
    private val version: String?,
    private val replays: Boolean = System.getProperty("quay.replays") == "true",
) {
    private var recorder: ReplayRecorder? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    val setup = TelemetrySetup(TelemetryApp.MACOS, PreferencesTelemetryStore(preferences)) { config ->
        Sentry.init({ options: SentryOptions ->
            // `gradle run` has no version.
            options.useQuay(
                if (version == null) config.copy(environment = "development") else config,
                version ?: "development",
            )
        }, true)
        Sentry.startSession()
        val sender = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        // This Sentry's, even when another server's took over by the time a segment is sent.
        val scopes = Sentry.getCurrentScopes()
        if (replays) {
            recorder = ReplayRecorder(page = "quay://mac") { segment -> sender.launch { scopes.send(segment) } }
        }
        sender.launch { CrashLogs(preferences).report(scopes) }
        // Records the app coming up, too.
        interacted()
        SentrySink(onClose = {
            recorder = null
            sender.cancel()
            Sentry.endSession()
        })
    }

    /** The user did something the pointer doesn't show: a key, or a swipe. */
    fun interacted() {
        val recorder = recorder ?: return
        if (recorder.interaction(System.currentTimeMillis())) {
            recorder.currentId?.let { id -> Sentry.configureScope { it.replayId = SentryId(id) } }
            wake.trySend(Unit)
        }
    }

    /**
     * [content], recorded for the replay once a second while the user does something and shortly after, and not at
     * all otherwise. What Compose draws in windows of its own (menus, dialogs) is not in it.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun Recorded(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
        if (!replays) {
            Box(modifier, content = content)
            return
        }
        val layer = rememberGraphicsLayer()
        val capture = remember { Capture() }
        LaunchedEffect(layer) {
            while (true) {
                wake.receive()
                while (true) {
                    val current = recorder?.takeIf { it.wantsFrame(System.currentTimeMillis()) } ?: break
                    val frame = capture.take(layer)
                    // Taking it takes a moment, in which another server's Sentry may have come.
                    if (frame != null && recorder === current) current.frame(frame, System.currentTimeMillis())
                    delay(FRAME_MS)
                }
            }
        }
        Box(
            modifier
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type == PointerEventType.Exit) continue
                            interacted()
                            val at = event.changes.first().position * capture.scale(IntSize(size.width, size.height))
                            recorder?.pointer(
                                at.x,
                                at.y,
                                pressed = event.type == PointerEventType.Press,
                                System.currentTimeMillis(),
                            )
                        }
                    }
                }
                .drawWithContent {
                    drawContent()
                    if (capture.due()) {
                        val factor = capture.scale(IntSize(size.width.toInt(), size.height.toInt()))
                        layer.record(size = IntSize((size.width * factor).toInt(), (size.height * factor).toInt())) {
                            scale(factor, Offset.Zero) { this@drawWithContent.drawContent() }
                        }
                    }
                },
            content = content,
        )
    }

    /** Draws the window once more into a layer when a frame is due, small enough to send. */
    private class Capture(private val encoder: CoroutineDispatcher = Dispatchers.Default) {
        /** Read while drawing, so asking for a frame redraws the window. */
        private var asked by mutableIntStateOf(0)
        private var drawn = 0

        fun due(): Boolean {
            val due = asked != drawn
            drawn = asked
            return due
        }

        fun scale(size: IntSize): Float = (MAX_WIDTH / size.width.coerceAtLeast(1)).coerceAtMost(1f)

        suspend fun take(layer: GraphicsLayer): ReplayFrame? {
            asked++
            // The first frame draws the layer; it is done once the next one starts.
            repeat(2) { withFrameNanos {} }
            if (drawn != asked || layer.size.width <= 0 || layer.size.height <= 0) return null
            val bitmap = layer.toImageBitmap()
            return withContext(encoder) {
                val image = Image.makeFromBitmap(bitmap.asSkiaBitmap())
                val webp = image.use { it.encodeToData(EncodedImageFormat.WEBP, QUALITY)?.bytes }
                webp?.let { ReplayFrame(it, bitmap.width, bitmap.height) }
            }
        }
    }

    private fun IScopes.send(segment: ReplaySegment) {
        var user: User? = null
        configureScope { user = it.user }
        val envelope = options.serializer
            .deserializeEnvelope(ByteArrayInputStream(segment.envelope(options, user))) ?: return
        captureEnvelope(envelope)
    }

    private fun ReplaySegment.envelope(options: SentryOptions, user: User?): ByteArray {
        val event = buildJsonObject {
            put("type", "replay_event")
            put("replay_type", "session")
            put("event_id", replayId)
            put("replay_id", replayId)
            put("segment_id", index)
            put("timestamp", endedMs / MS_PER_SECOND)
            put("replay_start_timestamp", replayStartedMs / MS_PER_SECOND)
            putJsonArray("urls") {}
            putJsonArray("error_ids") {}
            putJsonArray("trace_ids") {}
            put("platform", "javascript")
            put("release", options.release)
            put("environment", options.environment)
            putJsonObject("sdk") {
                put("name", "quay.replay")
                put("version", version ?: "development")
            }
            putJsonObject("contexts") {
                putJsonObject("os") {
                    put("name", "macOS")
                    put("version", System.getProperty("os.version"))
                }
            }
            user?.let {
                putJsonObject("user") {
                    put("id", it.id)
                    put("username", it.username)
                }
            }
        }.toString().encodeToByteArray()
        val recording = ("""{"segment_id":$index}""" + "\n" + JsonArray(events)).encodeToByteArray()
        return listOf(
            """{"event_id":"$replayId"}""".encodeToByteArray(),
            """{"type":"replay_event","length":${event.size}}""".encodeToByteArray(),
            event,
            """{"type":"replay_recording","length":${recording.size}}""".encodeToByteArray(),
            recording,
        ).fold(ByteArray(0)) { all, line -> all + line + NEWLINE }
    }

    private companion object {
        const val FRAME_MS = 1_000L
        const val MAX_WIDTH = 1_280f
        const val QUALITY = 45
        const val MS_PER_SECOND = 1_000.0
        const val NEWLINE = '\n'.code.toByte()
    }
}

private class PreferencesTelemetryStore(private val preferences: Preferences) : TelemetryStore {
    override var saved: String?
        get() = preferences.get(KEY, null)
        set(value) = if (value == null) preferences.remove(KEY) else preferences.put(KEY, value)

    private companion object {
        const val KEY = "telemetry"
    }
}
