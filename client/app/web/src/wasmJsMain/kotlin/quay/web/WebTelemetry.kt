@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryApp
import quay.telemetry.TelemetrySetup
import quay.telemetry.TelemetrySink
import quay.telemetry.TelemetryStore
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsModule

/**
 * Telemetry of the browser app, through Sentry's browser SDK (telemetry.mjs in the resources). Call it before Compose
 * makes its canvas, which replays need a hand in: it starts reporting as the server last said.
 */
internal fun webTelemetry(): TelemetrySetup {
    var beforeApp = true
    return TelemetrySetup(TelemetryApp.WEB, LocalStorageTelemetryStore) { config ->
        // The server and the page it serves are one build.
        SentryModule.start(config.dsn, config.environment, "quay@${config.serverVersion}", beforeApp)
        BrowserSink
    }.also { setup ->
        setup.startSaved()
        beforeApp = false
    }
}

internal fun WebAuthState.account(server: String): TelemetryAccount? =
    (this as? WebAuthState.SignedIn)?.let { TelemetryAccount(server, it.store.profileId.value, it.name) }

private object BrowserSink : TelemetrySink {
    override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) =
        SentryModule.distribution(name, value, unit, attributes.json())

    override fun problem(kind: String, title: String, attributes: Map<String, Any>) =
        SentryModule.problem(kind, title, attributes.json())

    override fun error(error: Throwable, where: String) = SentryModule.error(
        error::class.simpleName ?: "Error",
        error.message.orEmpty(),
        error.stackTraceToString(),
        where,
    )

    override fun user(account: TelemetryAccount?) =
        SentryModule.user(account?.profileId.orEmpty(), account?.name.orEmpty())

    override fun close() = SentryModule.stop()

    private fun Map<String, Any>.json(): String = JsonObject(
        mapValues { (_, value) ->
            when (value) {
                is Number -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> JsonPrimitive(value.toString())
            }
        },
    ).toString()
}

/** Private windows may refuse storage; the page then asks the server each time. */
private object LocalStorageTelemetryStore : TelemetryStore {
    override var saved: String?
        get() = runCatching { localGet(KEY) }.getOrNull()
        set(value) {
            runCatching { if (value == null) localRemove(KEY) else localSet(KEY, value) }
        }

    private const val KEY = "quay.telemetry"
}

@JsModule("./telemetry.mjs")
private external object SentryModule {
    fun start(dsn: String, environment: String, release: String, beforeApp: Boolean)
    fun stop()
    fun distribution(name: String, value: Double, unit: String, attributes: String)
    fun problem(kind: String, title: String, attributes: String)
    fun error(name: String, message: String, stack: String, where: String)
    fun user(id: String, username: String)
}
