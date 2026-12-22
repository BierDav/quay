package quay.telemetry

import kotlin.concurrent.Volatile

/** The profile that uses the app and the server it signed in to. */
data class TelemetryAccount(val server: String, val profileId: String, val name: String)

/** Where reports go: each platform's Sentry SDK. Attribute values are strings, numbers or booleans. */
interface TelemetrySink {
    /** One measurement of [name], to find its percentiles and every single case later. */
    fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>)

    /** Something that went wrong for the user without an exception; those of one [kind] make up one issue. */
    fun problem(kind: String, title: String, attributes: Map<String, Any>)

    /** An exception the app handled, met while doing [where]. */
    fun error(error: Throwable, where: String)

    /** Whose reports the next ones are; null while nobody is signed in. */
    fun user(account: TelemetryAccount?)

    fun close()
}

/**
 * Reports bugs, playback metrics and session replays to the Sentry the Quay server names ([TelemetrySetup]). Without
 * one, everything here does nothing.
 */
object Telemetry {
    const val MILLISECONDS = "millisecond"

    @Volatile private var sink: TelemetrySink? = null

    @Volatile private var account: TelemetryAccount? = null

    fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any> = emptyMap()) {
        sink?.distribution(name, value, unit, attributes.redacted())
    }

    fun problem(kind: String, title: String, attributes: Map<String, Any> = emptyMap()) {
        sink?.problem(kind, title, attributes.redacted())
    }

    fun error(error: Throwable, where: String) {
        sink?.error(error, where)
    }

    internal fun user(account: TelemetryAccount?) {
        this.account = account
        sink?.user(account)
    }

    /** Reports to [next] from now on, or nowhere. */
    fun use(next: TelemetrySink?) {
        sink?.close()
        sink = next
        next?.user(account)
    }
}

private fun Map<String, Any>.redacted(): Map<String, Any> =
    mapValues { (_, value) -> if (value is String) redacted(value) else value }
