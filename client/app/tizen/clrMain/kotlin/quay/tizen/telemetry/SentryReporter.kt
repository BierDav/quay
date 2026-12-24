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

/**
 * The names that no report may have. [read] gets them from the TV's storage, which the thread that draws shouldn't wait for: so they are
 * learned in the background at the start and with each sign-in, and stay known.
 */
private class Names(private val read: () -> List<String>) {
    @Volatile
    private var known: List<String>? = null

    fun learn(): List<String> {
        val found = read()
        Monitor.Enter(this)
        try {
            return (known.orEmpty() + found).distinct().also { known = it }
        } finally {
            Monitor.Exit(this)
        }
    }

    /** Reads them only for an error in the first moment of a run, which must not have a name either. */
    fun get(): List<String> = known ?: learn()
}

/** When reports are sent. */
class SendTimes(
    /** From the app's start on, which has better things to do. Only what ended the app last time doesn't wait: it may end soon again. */
    val first: Duration = 20.seconds,
    /** After Sentry didn't take one. */
    val again: Duration = 10.minutes,
)

/**
 * Reports to the Sentry project of [config]: Sentry has no SDK that runs here. All of it goes through files in [folder] and is sent
 * later, one after the other, so that no caller waits for the network, and what Sentry didn't get is sent another time. Whatever goes
 * wrong with a report, no caller hears of it and the next one is sent.
 */
internal class SentryReporter(
    config: TelemetryConfig,
    private val version: String,
    system: String?,
    folder: String,
    scope: CoroutineScope,
    private val times: SendTimes,
    readNames: () -> List<String>,
    private val onClose: (SentryReporter) -> Unit,
) : TelemetrySink {
    private val address = SentryAddress(config.dsn)
    private val names = Names(readNames)
    private val envelopes = SentryEnvelopes(config, version, system, names::get)
    private val queue = ReportQueue(folder, config.dsn)

    /** Reports to be written, off the caller's thread. */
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
        whateverHappens { names.learn() }
        for (report in toWrite) {
            whateverHappens {
                queue.add(report(), ReportKind.PLAYBACK)
                toSend.trySend(Unit)
            }
        }
    }

    private val sending = scope.launch {
        whateverHappens { queue.takeHostCrash(::keepHostCrash) }
        send(queue.all(ReportKind.FATAL))
        delay(times.first)
        for (go in toSend) {
            while (!send(queue.all())) delay(times.again)
        }
    }

    private fun keepHostCrash(lines: List<String>): Boolean {
        val now = DateTimeOffset.UtcNow
        val written = lines[0].toLongOrNull()?.takeIf { it in 0..now.ToUnixTimeMilliseconds() } ?: now.ToUnixTimeMilliseconds()
        val calls = lines.drop(HOST_LINES).map { it.trim() }.filter { it.startsWith("at ") }
        val error = ReportedException(lines[1], lines.getOrNull(2).orEmpty(), calls)
        val at = DateTimeOffset.FromUnixTimeMilliseconds(written)
        return queue.add(envelopes.failure(at, listOf(error), how = null, "fatal", account = null), ReportKind.FATAL)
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
     * Keeps [error] before it returns, because the app may end next. One that something caught is kept once, by its type and place, and
     * only so many are; one that ends the app always is.
     *
     * @param how what caught it, or null if nothing did
     * @param ends whether it ends the app or its start, so that it goes first at the next one
     */
    fun failed(error: Throwable, how: String?, ends: Boolean) = whateverHappens {
        val chain = reported(error)
        if (how == null || isNew(chain)) {
            val report = envelopes.failure(DateTimeOffset.UtcNow, chain, how, if (ends) "fatal" else "error", account)
            queue.add(report, if (ends) ReportKind.FATAL else ReportKind.ERROR)
            toSend.trySend(Unit)
        }
    }

    /** The place is the last call, and the last one of Quay's: many errors come from the same few functions of a library. */
    private fun isNew(chain: List<ReportedException>): Boolean {
        val place = chain.joinToString("\n") { error ->
            listOf(error.type, error.calls.firstOrNull(), error.calls.firstOrNull { it.startsWith("at quay.") }).joinToString(" ")
        }
        Monitor.Enter(told)
        try {
            return told.size < MAX_FAILURES && told.add(place)
        } finally {
            Monitor.Exit(told)
        }
    }

    /** In the background, where [quay.telemetry.TelemetrySetup] follows who is signed in; at the start nobody is. */
    override fun user(account: TelemetryAccount?) {
        this.account = account
        if (account != null) whateverHappens { names.learn() }
    }

    /** What wasn't sent is forgotten: the user moved to another server, or this one doesn't want reports any more. */
    override fun close() {
        onClose(this)
        writing.cancel()
        sending.cancel()
        queue.close()
    }

    /** Sends [files]. Whether Sentry can be asked again at once; not when it can't be reached or has enough for now. */
    private suspend fun send(files: List<String>): Boolean {
        if (files.isEmpty()) return true
        var client: HttpClient? = null
        try {
            val sentry = HttpClient { expectSuccess = false }
            client = sentry
            for (file in files) {
                val report = queue.read(file) ?: continue
                val status = withTimeout(PATIENCE) { sentry.send(report) }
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
            client?.close()
        }
    }

    private suspend fun HttpClient.send(report: String): Int = post(address.url) {
        header("X-Sentry-Auth", "Sentry sentry_version=7, sentry_client=quay.tizen/$version, sentry_key=${address.key}")
        setBody(TextContent(envelopes.sentNow(report), ContentType("application", "x-sentry-envelope")))
    }.status.value

    /** An error in the reports themselves must not end the app, nor the reports to come. */
    private inline fun whateverHappens(action: () -> Unit) {
        try {
            action()
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Throwable,
        ) {
            // Nobody to tell.
        }
    }

    private companion object {
        const val TOO_MANY = 429
        const val SERVER_ERROR = 500

        /** The time, the type and the message. */
        const val HOST_LINES = 3
    }
}
