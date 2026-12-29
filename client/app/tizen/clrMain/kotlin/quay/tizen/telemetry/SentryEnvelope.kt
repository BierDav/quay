package quay.tizen.telemetry

import System.DateTimeOffset
import System.Globalization.CultureInfo
import System.Guid
import System.Uri
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import quay.telemetry.ReplaySegment
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryConfig
import quay.telemetry.redacted

private const val SDK_NAME = "quay.tizen"
private const val MAKER = "Samsung"
private const val MAX_TEXT = 1_000
private const val MAX_CALLS = 60
private const val MAX_CAUSES = 5

/** Sentry cuts a tag off there. */
private const val MAX_TAG = 200

/** What the TV says about itself: what its owner calls it, such as "Living room", and its model. Null for what it doesn't say. */
data class TvDevice(val name: String? = null, val model: String? = null)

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

/** Whether [metric] says how a profile uses the app ([quay.telemetry.Usage]), which it does under the profile's name. */
internal fun isUsage(metric: String): Boolean = metric.startsWith("usage.")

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

/**
 * Writes reports the way Sentry's own SDKs do: https://develop.sentry.dev/sdk/foundations/transport/envelopes/
 *
 * Whose TV it was is said by the profile's id and by what the TV calls itself ([device]). [names] are those of the profiles signed in here;
 * they are taken out of all other texts. It is asked once for each report, also on the thread that draws.
 *
 * @param replay the id of the replay that shows what led to a report, if there is one
 */
internal class SentryEnvelopes(
    private val config: TelemetryConfig,
    private val version: String,
    private val system: String?,
    private val device: TvDevice,
    private val names: () -> List<String>,
    private val replay: () -> String?,
) {
    private val release = "quay-tv@$version"
    private val trace = id()

    fun metric(at: DateTimeOffset, name: String, value: Double, unit: String, attributes: Map<String, Any>, account: TelemetryAccount?): String {
        val usage = isUsage(name)
        val known = if (usage) emptyList() else known(account)
        val nameless = attributes.mapValues { (key, value) -> if (value is String && key != TITLE) withoutNames(value, known) else value }
        val all = nameless + listOfNotNull(
            "sentry.release" to release,
            "sentry.environment" to config.environment,
            "sentry.sdk.name" to SDK_NAME,
            "sentry.sdk.version" to version,
            account?.let { "user.id" to it.profileId },
            account?.takeIf { usage }?.let { "user.name" to it.name },
            device.name?.let { "device.name" to it },
            device.model?.let { "device.model" to it },
            replay()?.let { "sentry.replay_id" to it },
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

    fun problem(at: DateTimeOffset, kind: String, title: String, attributes: Map<String, Any>, account: TelemetryAccount?): String {
        val known = known(account)
        // Telemetry has taken the secrets of URLs out.
        val tags = attributes.mapValues { (key, value) ->
            val tag = withoutJsonSecrets(plain(value))
            text((if (key == TITLE) tag else withoutNames(tag, known)).take(MAX_TAG))
        }
        return event(
            at,
            "warning",
            account,
            "message" to json("message" to text(clean(title, known).take(MAX_TEXT))),
            "fingerprint" to JsonArray(listOf(text(kind))),
            "tags" to JsonObject(tags),
        )
    }

    /**
     * With as many calls as fit in a report.
     *
     * @param how what caught it, or null if nothing did
     * @param level "fatal" if it ended the app
     */
    fun failure(at: DateTimeOffset, chain: List<ReportedException>, how: String?, level: String, account: TelemetryAccount?): String {
        val known = known(account)
        var calls = MAX_CALLS
        while (true) {
            val report = failure(at, chain, how, level, account, known, calls)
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
        known: List<String>,
        calls: Int,
    ): String {
        val mechanism = json("type" to text(how ?: "unhandled"), "handled" to JsonPrimitive(how != null))
        // The cause comes first.
        val values = chain.reversed().map {
            json(
                "type" to text(it.type),
                "value" to text(clean(it.message, known).take(MAX_TEXT)),
                "mechanism" to mechanism,
                "stacktrace" to json("frames" to JsonArray(it.calls.take(calls).reversed().map { call -> frame(call, known) })),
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
            "contexts" to JsonObject(
                tv() + listOfNotNull(
                    "trace" to json("trace_id" to text(trace), "span_id" to text(id().take(16))),
                    replay()?.let { "replay" to json("replay_id" to text(it)) },
                ),
            ),
        )
        if (account != null) fields["user"] = json("id" to text(account.profileId))
        what.forEach { (name, value) -> fields[name] = value }
        return envelope(json("event_id" to text(id), "sdk" to sdk), json("type" to text("event")), JsonObject(fields))
    }

    /** A piece of a replay of [account]'s. Much longer than a report ([MAX_REPORT]), so it is never one of those that wait in files. */
    fun replay(piece: ReplaySegment, account: TelemetryAccount): String {
        val event = json(
            "type" to text("replay_event"),
            "replay_type" to text("session"),
            "event_id" to text(piece.replayId),
            "replay_id" to text(piece.replayId),
            "segment_id" to JsonPrimitive(piece.index),
            "timestamp" to JsonPrimitive(piece.endedMs / 1000.0),
            "replay_start_timestamp" to JsonPrimitive(piece.replayStartedMs / 1000.0),
            "urls" to JsonArray(emptyList()),
            "error_ids" to JsonArray(emptyList()),
            "trace_ids" to JsonArray(emptyList()),
            // It is made as if of a web page.
            "platform" to text("javascript"),
            "release" to text(release),
            "environment" to text(config.environment),
            // Else Sentry adds the address that a web page's report comes from, which the TV's other reports don't have.
            "sdk" to JsonObject(sdk + ("settings" to json("infer_ip" to text("never")))),
            "contexts" to JsonObject(tv()),
            "user" to json("id" to text(account.profileId)),
        ).toString()
        val recording = "{\"segment_id\":${piece.index}}\n${JsonArray(piece.events)}"
        val header = json("event_id" to text(piece.replayId), "sdk" to sdk)
        return "$header\n${itemHeader("replay_event", event)}\n$event\n${itemHeader("replay_recording", recording)}\n$recording\n"
    }

    /** With the length, without which an item ends with its line. */
    private fun itemHeader(type: String, content: String) =
        json("type" to text(type), "length" to JsonPrimitive(content.encodeToByteArray().size))

    private fun tv(): Map<String, JsonElement> {
        val known = listOfNotNull(device.name?.let { "name" to text(it) }, device.model?.let { "model" to text(it) })
        return mapOf(
            "os" to json("name" to text("Tizen"), "version" to text(system.orEmpty())),
            "device" to JsonObject(mapOf("manufacturer" to text(MAKER), "brand" to text(MAKER)) + known),
        )
    }

    /** [envelope] with the time it is sent at, by which Sentry corrects the times of a TV whose clock is wrong. */
    fun sentNow(envelope: String): String = "{\"sent_at\":\"${time(DateTimeOffset.UtcNow)}\"," + envelope.drop(1)

    /** A line each: JSON has no line breaks of its own. */
    private fun envelope(header: JsonObject, item: JsonObject, content: JsonObject) = "$header\n$item\n$content\n"

    private val sdk get() = json("name" to text(SDK_NAME), "version" to text(version))

    private fun known(account: TelemetryAccount?): List<String> = names() + listOfNotNull(account?.name)

    private fun frame(call: String, known: List<String>): JsonObject {
        // A line of the message can look like a call, and have an address in it.
        val line = clean(call, known)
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

        /** The keys of Quay's API whose values are secrets, or names of people. */
        const val SECRET_KEYS = "token|pollToken|code|codeVerifier|password|username|displayName|display_name"

        /**
         * One of them in JSON that an error quotes, also when that is cut off in front of the name or behind the value, or is a string in
         * JSON itself. PowerSync's own codes are none.
         */
        val JSON_SECRET = Regex("""(?<![A-Za-z0-9_])((?:$SECRET_KEYS)\\*"\s*:\s*\\*")(?!PSYNC_)(?:[^"\\\r\n]|\\.)*""")

        /** kotlinx.serialization ends its errors with some characters around the place: maybe the end of a secret without its name. */
        val JSON_INPUT = Regex("""(JSON input: )[\s\S]*""")

        /** The one text that may have a profile's name in it: films are called after people. */
        const val TITLE = "video.title"

        fun clean(text: String, names: List<String>): String = withoutNames(withoutJsonSecrets(redacted(text)), names)

        /** The longest first, so that nothing of it stays when a part of it is a name too. */
        fun withoutNames(text: String, names: List<String>): String {
            var left = text
            for (name in names.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }) {
                // In a variable: DotKt can't use a string right from .NET as a CharSequence.
                val inAddress: String = Uri.EscapeDataString(name)
                for (form in listOf(name, inAddress, inAddress.replace("%20", "+")).distinct()) left = withoutWord(left, form)
            }
            return left
        }

        /** Only whole words: the profile "Al" isn't meant by "Also". */
        private fun withoutWord(text: String, word: String): String {
            val left = StringBuilder()
            var from = 0
            while (true) {
                val at = text.indexOf(word, from, ignoreCase = true)
                if (at < 0) return left.append(text.substring(from)).toString()
                val end = at + word.length
                val whole = !(at > 0 && text[at - 1].isLetterOrDigit()) && !(end < text.length && text[end].isLetterOrDigit())
                left.append(text.substring(from, at)).append(if (whole) "[profile]" else text.substring(at, end))
                from = end
            }
        }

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
