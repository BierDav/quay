package quay.tizen.telemetry

import System.DateTimeOffset
import System.Threading.Monitor
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryConfig
import quay.telemetry.TelemetrySink

/** Of one run of the app. An error that comes with every picture must not fill Sentry. */
private const val MAX_FAILURES = 20
private const val WAITING = 64
private val PATIENCE = 30.seconds

/** When reports are sent. */
class SendTimes(
    /** From the app's start on, which has better things to do. */
    val first: Duration = 20.seconds,
    /** After Sentry didn't take one. */
    val again: Duration = 10.minutes,
)

/**
 * Reports to the Sentry project of [config]: Sentry has no SDK that runs here. All of it goes through files in [folder] and is sent
 * later, one after the other, so that no caller waits for the network, and what Sentry didn't get is sent another time.
 */
internal class SentryReporter(
    config: TelemetryConfig,
    private val version: String,
    system: String?,
    folder: String,
    private val scope: CoroutineScope,
    private val times: SendTimes,
) : TelemetrySink {
    private val address = SentryAddress(config.dsn)
    private val envelopes = SentryEnvelopes(config, version, system)
    private val queue = ReportQueue(folder)

    /** Reports to be written, by the thread that sends them. */
    private val toWrite = Channel<() -> String>(WAITING, BufferOverflow.DROP_OLDEST)
    private val toSend = Channel<Unit>(Channel.CONFLATED)
    private val told = HashSet<String>()

    @Volatile
    private var account: TelemetryAccount? = null

    init {
        queue.open()
        toSend.trySend(Unit)
    }

    private val writing = scope.launch {
        queue.takeHostCrash()?.let { lines ->
            val at = DateTimeOffset.FromUnixTimeMilliseconds(lines[0].toLongOrNull() ?: DateTimeOffset.UtcNow.ToUnixTimeMilliseconds())
            val calls = lines.drop(ReportQueue.HOST_LINES).map { it.trim() }.filter { it.startsWith("at ") }
            queue.add(envelopes.failure(at, listOf(ReportedException(lines[1], lines[2], calls)), how = null, account = null), error = true)
            toSend.trySend(Unit)
        }
        for (report in toWrite) {
            queue.add(report(), error = false)
            toSend.trySend(Unit)
        }
    }

    private val sending = scope.launch {
        delay(times.first)
        for (go in toSend) {
            while (!sendAll()) delay(times.again)
        }
    }

    override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) {
        val at = DateTimeOffset.UtcNow
        val who = account
        toWrite.trySend { envelopes.metric(at, name, value, unit, attributes, who) }
    }

    override fun problem(kind: String, title: String, attributes: Map<String, Any>) {
        val at = DateTimeOffset.UtcNow
        val who = account
        toWrite.trySend { envelopes.problem(at, kind, title, attributes, who) }
    }

    /**
     * Keeps [error] before it returns, because the app may end next. Each once, by its type and place.
     *
     * @param how what caught it, or null if nothing did and it ends the app
     */
    fun failed(error: Throwable, how: String?) {
        val chain = reported(error)
        val place = chain.joinToString("\n") { it.type + it.calls.firstOrNull() }
        if (!isNew(place)) return
        queue.add(envelopes.failure(DateTimeOffset.UtcNow, chain, how, account), error = true)
        toSend.trySend(Unit)
    }

    private fun isNew(place: String): Boolean {
        Monitor.Enter(told)
        try {
            return told.size < MAX_FAILURES && told.add(place)
        } finally {
            Monitor.Exit(told)
        }
    }

    override fun user(account: TelemetryAccount?) {
        this.account = account
    }

    /** What wasn't sent is forgotten: the user moved to another server, or this one doesn't want reports any more. */
    override fun close() {
        writing.cancel()
        sending.cancel()
        queue.close()
    }

    /** Whether Sentry can be asked again at once; not when it can't be reached or has enough for now. */
    private suspend fun sendAll(): Boolean {
        val files = queue.all()
        if (files.isEmpty()) return true
        val client = HttpClient { expectSuccess = false }
        try {
            for (file in files) {
                val report = queue.read(file) ?: continue
                val status = withTimeout(PATIENCE) { client.send(report) }
                if (status == TOO_MANY || status >= SERVER_ERROR) return false
                // Also what it refuses: it would every time.
                queue.remove(file)
            }
            return true
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            // Unless this job itself was ended: a timeout is a CancellationException too.
            currentCoroutineContext().ensureActive()
            return false
        } finally {
            client.close()
        }
    }

    private suspend fun HttpClient.send(report: String): Int = post(address.url) {
        header("X-Sentry-Auth", "Sentry sentry_version=7, sentry_client=quay.tizen/$version, sentry_key=${address.key}")
        setBody(TextContent(report, ContentType("application", "x-sentry-envelope")))
    }.status.value

    private companion object {
        const val TOO_MANY = 429
        const val SERVER_ERROR = 500
    }
}
