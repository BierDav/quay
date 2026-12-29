package quay.telemetry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import quay.api.QuayApiClient
import quay.api.generated.models.ClientTelemetry

/** Which of the server's Sentry projects an app reports to. */
enum class TelemetryApp {
    ANDROID,
    MACOS,
    WEB,

    /** The app for Samsung TVs. */
    TIZEN,
}

/** The Sentry project [server] has for this app, and whether it takes [replays]; only the Samsung TV app asks that. */
@Serializable
data class TelemetryConfig(
    val server: String,
    val dsn: String,
    val environment: String,
    val serverVersion: String,
    val replays: Boolean = true,
    /** Whether the server collects how profiles use the app ([Usage]). */
    val usage: Boolean = false,
)

/** Keeps the last configuration on the device, so the next start reports from its first moment. */
interface TelemetryStore {
    var saved: String?
}

/**
 * Turns reporting on as the server the user signed in to says, and off when it has no Sentry: the apps are public and
 * work with any Quay server, so none has a Sentry project built in.
 */
class TelemetrySetup(
    private val app: TelemetryApp,
    private val store: TelemetryStore,
    private val ask: suspend (server: String) -> TelemetryAnswer = { askServer(it) },
    /** The server runs another version now; the SDK goes on as it is. */
    private val updated: (TelemetryConfig) -> Unit = {},
    /** Starts the platform's SDK, of which there is one per process. */
    private val start: (TelemetryConfig) -> TelemetrySink,
) {
    private var current: TelemetryConfig? = null

    /** Reports as the server last said, before anything else of the app runs. */
    fun startSaved() {
        val saved = store.saved ?: return
        runCatching { Json.decodeFromString<TelemetryConfig>(saved) }.getOrNull()?.let(::use)
    }

    /**
     * Follows who is signed in, and to which server, for as long as the app runs. An app that only ever talks to one
     * [server] names it, and reports before anyone signs in as well.
     */
    suspend fun follow(accounts: Flow<TelemetryAccount?>, server: String? = null) =
        accounts.distinctUntilChanged().collectLatest { account ->
            val target = account?.server ?: server
            // Another server's Sentry has no business with this one's users, however long the answer takes.
            if (target != null && target != current?.server) use(null)
            Telemetry.user(account)
            if (target != null) reportTo(target)
            if (account != null && current?.usage == true) Usage.follow(account.profileId, account.sharesUsage)
        }

    private suspend fun reportTo(server: String) {
        when (val answer = ask(server)) {
            TelemetryAnswer.Unreachable -> Unit

            is TelemetryAnswer.Server -> {
                val config = answer.telemetry?.dsn(app)?.let {
                    val replays = app != TelemetryApp.TIZEN || answer.telemetry.tizenNoReplays != true
                    TelemetryConfig(
                        server,
                        it,
                        answer.telemetry.environment,
                        answer.version,
                        replays,
                        answer.telemetry.usage == true,
                    )
                }
                use(config)
            }
        }
    }

    private fun use(config: TelemetryConfig?) {
        val running = current
        if (config == running) return
        if (config != null && config == running?.copy(serverVersion = config.serverVersion, usage = config.usage)) {
            current = config
            updated(config)
        } else {
            // First the old one ends: closing it later would close the new one.
            Telemetry.use(null)
            // The app works without; a configuration no SDK takes must not end every start to come either.
            val sink = config?.let { runCatching { start(it) }.getOrNull() }
            Telemetry.use(sink)
            current = config.takeIf { sink != null }
        }
        store.saved = current?.let(Json::encodeToString)
    }
}

/** What a server says about telemetry. */
sealed interface TelemetryAnswer {
    data object Unreachable : TelemetryAnswer

    /** [telemetry] is null when the server has no Sentry, or is too old to say. */
    data class Server(val version: String, val telemetry: ClientTelemetry?) : TelemetryAnswer
}

private fun ClientTelemetry.dsn(app: TelemetryApp): String? = when (app) {
    TelemetryApp.ANDROID -> androidDsn
    TelemetryApp.MACOS -> macosDsn
    TelemetryApp.WEB -> webDsn
    TelemetryApp.TIZEN -> tizenDsn
}

@Suppress("TooGenericExceptionCaught") // Whatever keeps the server from answering, the next start asks again.
private suspend fun askServer(server: String): TelemetryAnswer {
    val client = QuayApiClient(server, { null })
    return try {
        val response = client.system.getClientConfig()
        when {
            response.success -> response.body().let { TelemetryAnswer.Server(it.version, it.telemetry) }
            response.status == HTTP_NOT_FOUND -> TelemetryAnswer.Server("", null)
            else -> TelemetryAnswer.Unreachable
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        TelemetryAnswer.Unreachable
    } finally {
        client.close()
    }
}

private const val HTTP_NOT_FOUND = 404
