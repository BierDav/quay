package quay.tizen.telemetry

import System.DateTimeOffset
import System.Globalization.CultureInfo
import System.Guid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryConfig
import quay.telemetry.redacted

private const val SDK_NAME = "quay.tizen"
private const val MAX_TEXT = 1_000
private const val MAX_CALLS = 60
private const val MAX_CAUSES = 5

/** Sentry cuts a tag off there. */
private const val MAX_TAG = 200

/** Where a Sentry project takes reports; [dsn] is `https://key@host/project`. */
internal class SentryAddress(dsn: String) {
    val url: String
    val key: String

    init {
        val parts = requireNotNull(DSN.matchEntire(dsn)) { "Not a Sentry DSN" }.groupValues
        key = parts[2]
        url = "${parts[1]}://${parts[3]}${parts[4]}/api/${parts[5]}/envelope/"
    }

    private companion object {
        val DSN = Regex("""(https?)://([^:@/]+)(?::[^@/]*)?@([^/@]+)(/.*)?/(\d+)/?""")
    }
}

/** An exception as a report shows it. [calls] are the lines of its stack trace that start with "at", the last call first. */
internal class ReportedException(val type: String, val message: String, val calls: List<String>)

/** [error] and what caused it. */
internal fun reported(error: Throwable): List<ReportedException> = buildList {
    var next: Throwable? = error
    while (next != null && size < MAX_CAUSES) {
        val own: String = next.stackTraceToString().substringBefore("\nCaused by").substringAfterLast("--- End of inner exception stack trace ---")
        val calls = own.lines().map { it.trim() }.filter { it.startsWith("at ") }
        add(ReportedException(next::class.simpleName ?: "Throwable", next.message.orEmpty(), calls))
        next = next.cause
    }
}

/** Writes reports the way Sentry's own SDKs do: https://develop.sentry.dev/sdk/foundations/transport/envelopes/ */
internal class SentryEnvelopes(private val config: TelemetryConfig, private val version: String, private val system: String?) {
    private val release = "quay-tv@$version"
    private val trace = id()

    fun metric(at: DateTimeOffset, name: String, value: Double, unit: String, attributes: Map<String, Any>, account: TelemetryAccount?): String {
        val all = attributes + listOfNotNull(
            "sentry.release" to release,
            "sentry.environment" to config.environment,
            "sentry.sdk.name" to SDK_NAME,
            "sentry.sdk.version" to version,
            account?.let { "user.id" to it.profileId },
            account?.let { "user.name" to it.name },
        )
        val item = json(
            "timestamp" to JsonPrimitive(at.ToUnixTimeMilliseconds() / 1000.0),
            "type" to text("distribution"),
            "name" to text(name),
            "value" to JsonPrimitive(value),
            "unit" to text(unit),
            "trace_id" to text(trace),
            "attributes" to JsonObject(all.mapValues { (_, value) -> attribute(value) }),
        )
        val header = json(
            "type" to text("trace_metric"),
            "item_count" to JsonPrimitive(1),
            "content_type" to text("application/vnd.sentry.items.trace-metric+json"),
        )
        return envelope(json("sdk" to sdk), header, json("items" to JsonArray(listOf(item))))
    }

    fun problem(at: DateTimeOffset, kind: String, title: String, attributes: Map<String, Any>, account: TelemetryAccount?): String = event(
        at,
        "warning",
        account,
        "message" to json("message" to text(clean(title).take(MAX_TEXT))),
        "fingerprint" to JsonArray(listOf(text(kind))),
        // Telemetry has taken the secrets of URLs out.
        "tags" to JsonObject(attributes.mapValues { (_, value) -> text(withoutJsonSecrets(plain(value)).take(MAX_TAG)) }),
    )

    /**
     * With as many calls as fit in a report.
     *
     * @param how what caught it, or null if nothing did
     * @param level "fatal" if it ended the app
     */
    fun failure(at: DateTimeOffset, chain: List<ReportedException>, how: String?, level: String, account: TelemetryAccount?): String {
        var calls = MAX_CALLS
        while (true) {
            val report = failure(at, chain, how, level, account, calls)
            if (report.length <= MAX_REPORT || calls == 0) return report
            calls /= 2
        }
    }

    private fun failure(
        at: DateTimeOffset,
        chain: List<ReportedException>,
        how: String?,
        level: String,
        account: TelemetryAccount?,
        calls: Int,
    ): String {
        val mechanism = json("type" to text(how ?: "unhandled"), "handled" to JsonPrimitive(how != null))
        // The cause comes first.
        val values = chain.reversed().map {
            json(
                "type" to text(it.type),
                "value" to text(clean(it.message).take(MAX_TEXT)),
                "mechanism" to mechanism,
                "stacktrace" to json("frames" to JsonArray(it.calls.take(calls).reversed().map(::frame))),
            )
        }
        return event(at, level, account, "exception" to json("values" to JsonArray(values)))
    }

    private fun event(at: DateTimeOffset, level: String, account: TelemetryAccount?, vararg what: Pair<String, JsonElement>): String {
        val id = id()
        val fields = linkedMapOf(
            "event_id" to text(id),
            "timestamp" to text(time(at)),
            "platform" to text("other"),
            "level" to text(level),
            "release" to text(release),
            "environment" to text(config.environment),
            "sdk" to sdk,
            "contexts" to json(
                "trace" to json("trace_id" to text(trace), "span_id" to text(id().take(16))),
                "os" to json("name" to text("Tizen"), "version" to text(system.orEmpty())),
            ),
        )
        if (account != null) fields["user"] = json("id" to text(account.profileId), "username" to text(account.name))
        what.forEach { (name, value) -> fields[name] = value }
        return envelope(json("event_id" to text(id), "sdk" to sdk), json("type" to text("event")), JsonObject(fields))
    }

    /** [envelope] with the time it is sent at, by which Sentry corrects the times of a TV whose clock is wrong. */
    fun sentNow(envelope: String): String = "{\"sent_at\":\"${time(DateTimeOffset.UtcNow)}\"," + envelope.drop(1)

    /** A line each: JSON has no line breaks of its own. */
    private fun envelope(header: JsonObject, item: JsonObject, content: JsonObject) = "$header\n$item\n$content\n"

    private val sdk get() = json("name" to text(SDK_NAME), "version" to text(version))

    private fun frame(call: String): JsonObject {
        // A line of the message can look like a call, and have an address in it.
        val line = clean(call)
        val parts = CALL.matchEntire(line)?.groupValues ?: return json("function" to text(line.take(MAX_TEXT)))
        val module = parts[1].substringBeforeLast('.', "").trimEnd('.')
        val frame = linkedMapOf(
            "function" to text(parts[1].substringAfterLast('.')),
            "module" to text(module),
            "in_app" to JsonPrimitive(module.startsWith("quay.") || module.startsWith("Quay.")),
        )
        if (parts[3] != "") {
            frame["filename"] = text(parts[2].substringAfterLast('/'))
            frame["lineno"] = JsonPrimitive(parts[3].toInt())
        }
        return JsonObject(frame)
    }

    private companion object {
        /** `at quay.Some.method(String text) + 0x1c in /a/file.kt:line 12`; what comes after the arguments may be missing. */
        val CALL = Regex("""at ([^(]+?)(?:\(.*?\))?(?: \+ 0x[0-9a-fA-F]+)?(?: in (.*):line (\d+))?""")

        /**
         * A secret of Quay's API in JSON that an error quotes, also when that is cut off in front of the name or behind the value, or is
         * a string in JSON itself. PowerSync's own codes are none.
         */
        val JSON_SECRET =
            Regex("""(?<![A-Za-z0-9_])((?:token|pollToken|code|codeVerifier|password)\\*"\s*:\s*\\*")(?!PSYNC_)(?:[^"\\\r\n]|\\.)*""")

        /** kotlinx.serialization ends its errors with some characters around the place: maybe the end of a secret without its name. */
        val JSON_INPUT = Regex("""(JSON input: )[\s\S]*""")

        fun clean(text: String): String = withoutJsonSecrets(redacted(text))

        fun withoutJsonSecrets(text: String): String = text.replace(JSON_INPUT, "$1[redacted]").replace(JSON_SECRET, "$1[redacted]")

        fun time(at: DateTimeOffset): String = at.UtcDateTime.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'", CultureInfo.InvariantCulture)

        fun id(): String = Guid.NewGuid().ToString("N")

        fun text(value: String) = JsonPrimitive(value)

        fun json(vararg fields: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*fields))

        /** DotKt prints a Boolean as "True". */
        fun plain(value: Any): String = when (value) {
            true -> "true"
            false -> "false"
            else -> value.toString()
        }

        fun attribute(value: Any): JsonObject = when (value) {
            is Boolean -> json("type" to text("boolean"), "value" to JsonPrimitive(value))
            is Int -> json("type" to text("integer"), "value" to JsonPrimitive(value))
            is Long -> json("type" to text("integer"), "value" to JsonPrimitive(value))
            is Double -> json("type" to text("double"), "value" to JsonPrimitive(value))
            else -> json("type" to text("string"), "value" to text(value.toString().take(MAX_TEXT)))
        }
    }
}
