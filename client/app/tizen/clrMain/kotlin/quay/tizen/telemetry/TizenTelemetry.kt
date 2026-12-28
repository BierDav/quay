package quay.tizen.telemetry

import System.IO.File
import System.IO.Path
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import quay.telemetry.TelemetryAccount
import quay.telemetry.TelemetryApp
import quay.telemetry.TelemetrySetup
import quay.telemetry.TelemetryStore
import quay.telemetry.Usage
import quay.tizen.auth.ProfileStore
import quay.tizen.auth.TizenAuthState
import quay.tizen.auth.replacePrivately

/**
 * The TV app's reports: what the shared code tells `Telemetry`, and errors. As in the other apps the Quay server names the Sentry
 * project; without one, nothing is collected. docs/telemetry.md
 *
 * @param encode makes a WebP picture for the replays; without it there are none
 * @param pictureLimitMs how long taking one may hold up a frame, before there are no more
 */
class TizenTelemetry(
    data: String,
    version: String,
    scope: CoroutineScope,
    times: SendTimes = SendTimes(),
    device: TvDevice = TvDevice(),
    encode: ((ScreenPicture) -> ByteArray?)? = null,
    pictureLimitMs: Double = PICTURE_LIMIT_MS,
) {
    @Volatile
    private var reporter: SentryReporter? = null
    private val folder = Path.Combine(data, "reports")
    private val profiles = ProfileStore(data)

    /** Also of those who aren't signed in yet, as at the start: an error's text could name anyone. */
    private fun names(): List<String> = runCatching { profiles.load().profiles.map { it.name } }.getOrDefault(emptyList())

    private val setup = TelemetrySetup(TelemetryApp.TIZEN, FileTelemetryStore(data)) { config ->
        SentryReporter(
            config,
            version,
            tizenVersion(),
            device,
            folder,
            scope,
            times,
            encode,
            pictureLimitMs,
            ::names,
            onClose = { if (reporter === it) reporter = null },
        ).also { reporter = it }
    }

    /** For what draws the app. */
    val screen = ScreenRecording { reporter?.screen }

    /** Reports as the server last said, from the app's first moment on. Needs no network. */
    fun startSaved() {
        Usage.runsOn("tizen", mapOf("os.name" to "Tizen", "os.version" to tizenVersion()))
        setup.startSaved()
        // The app may have ended between making the folder and saving what for.
        if (reporter == null) runCatching { ReportQueue.forget(folder) }
    }

    /** Asks the server of whoever is signed in, for as long as the app runs. */
    suspend fun follow(states: Flow<TizenAuthState>) = setup.follow(
        states.map { state -> (state as? TizenAuthState.SignedIn)?.let { TelemetryAccount(it.server, it.store.profileId.value, it.name, it.store.shareUsage.enabled) } },
    )

    /** Something caught [error], and the app goes on. [how] names what did. */
    fun failed(error: Throwable, how: String) = reporter?.failed(error, how, ends = false) ?: Unit

    /** The app couldn't start because of [error]. As it may at every start, the next one sends this at once. */
    fun failedToStart(error: Throwable) = reporter?.failed(error, how = "start", ends = true) ?: Unit

    /** Nothing caught [error], and the app ends when this returns. */
    fun crashed(error: Throwable) = reporter?.failed(error, how = null, ends = true) ?: Unit
}

private class FileTelemetryStore(data: String) : TelemetryStore {
    private val file = Path.Combine(data, "telemetry.json")

    override var saved: String?
        get() = runCatching { if (File.Exists(file)) File.ReadAllText(file) else null }.getOrNull()
        set(value) {
            runCatching { if (value == null) File.Delete(file) else replacePrivately(file, value) }
        }
}

/** Such as "9.0"; null if the TV doesn't say. */
private fun tizenVersion(): String? = runCatching {
    // In a variable: DotKt can't use a string right from .NET as a CharSequence.
    val text: String = File.ReadAllText("/etc/tizen-release")
    Regex("""\d+(\.\d+)+""").find(text)?.value
}.getOrNull()
