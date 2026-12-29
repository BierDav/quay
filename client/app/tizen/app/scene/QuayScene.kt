package quay.tizen.scene

import System.Environment
import System.IO.Path
import androidx.compose.runtime.Composable
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import org.jetbrains.skia.Canvas
import quay.data.di.ActiveProfileHost
import quay.data.sync.QuayConnectionFactory
import quay.data.sync.syncWhileInUse
import quay.telemetry.Usage
import quay.tizen.FailurePage
import quay.tizen.FileUiStateStorage
import quay.tizen.QuayTizenApp
import quay.tizen.QuayTizenRemote
import quay.tizen.ReportFailure
import quay.tizen.auth.ProfileStore
import quay.tizen.auth.ServerAddress
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.TizenAuthState
import quay.tizen.emptyImageCache
import quay.tizen.installImageLoader
import quay.tizen.telemetry.PICTURE_LIMIT_MS
import quay.tizen.telemetry.ScreenRecording
import quay.tizen.telemetry.TizenTelemetry
import quay.tizen.telemetry.TvDevice
import quay.tizen.webp
import quay.ui.i18n.FileLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.TvTranslations
import tvscene.SceneEnvironment
import tvscene.SceneHost
import tvscene.SceneKey
import tvscene.ScenePlayerState
import tvscene.SceneTextInputState
import tvscene.TvScene
import tvscene.compose.ComposeContent
import tvscene.skia.SkiaContent
import tvscene.skia.SkiaTvScene

private const val LOG_INFO = 1
private const val LOG_WARN = 2
private const val LOG_ERROR = 3
private const val MAX_PLACE = 160

// tvs_app_event_type
private const val APP_HIDDEN = 1
private const val APP_SHOWN = 2

/**
 * Quay in the TV host's window. Called again when the TV took the GL context away: the app itself goes on.
 *
 * @param model the TV's, or null if it doesn't say
 */
fun createQuayScene(env: SceneEnvironment, model: String?): TvScene {
    val app = QuayApplication.of(env, model)
    return SkiaTvScene(env) { scene ->
        GuardedContent(
            scene.host,
            pages = { failed ->
                QuayContent(scene) { remote ->
                    ReportFailure(failed)
                    QuayTizenApp(
                        remote,
                        app.auth,
                        app.uiStates,
                        app.scope,
                        app.language,
                        app.translations,
                        onPages = { app.telemetry.screen.pagesShown(it) },
                    )
                }
            },
            sorry = { error, again ->
                app.uiStates.forget()
                QuayContent(scene) { remote -> FailurePage(remote, describe(error), again) }
            },
            heard = { app.appEvent(it) },
            report = { app.telemetry.failed(it, how = "page") },
        )
    }
}

/** Nothing in the library caught [error], which ends the app. On any thread. */
fun reportCrash(error: Throwable) = QuayApplication.reports?.crashed(error) ?: Unit

/** For the replays: what draws the scene takes pictures of it. */
fun screenRecording(): ScreenRecording? = QuayApplication.reports?.screen

/** Its kind and where in Quay it happened: enough to find it from a photo of the screen. */
private fun describe(error: Throwable): String {
    val calls = error.stackTraceToString().lines().map { it.trim() }.filter { it.startsWith("at ") }
    val place = calls.firstOrNull { it.startsWith("at quay.") } ?: calls.firstOrNull() ?: ""
    return "${error::class.simpleName} ${place.take(MAX_PLACE)}"
}

/** What lives as long as the process, whatever becomes of the window. */
private class QuayApplication(env: SceneEnvironment, model: String?) {
    private val failures = CoroutineExceptionHandler { _, e ->
        host.log(LOG_ERROR, "quay: in the background: ${describe(e)}")
        reports?.failed(e, how = "background")
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + failures)
    val telemetry: TizenTelemetry

    /** The scene that shows now; a closed one's ignores what it is told. */
    @Volatile
    var host: SceneHost = env.host
    val auth: TizenAuth
    val uiStates: FileUiStateStorage
    val language: LanguageSettings
    val translations: TvTranslations

    /** Whether the app is in sight. A video that plays keeps it there; behind another app or the TV's menu the player pauses. */
    private val shown = MutableStateFlow(true)

    init {
        val data = checkNotNull(env.dataDir) { "The host gave no data folder" }
        telemetry = TizenTelemetry(
            data,
            APP_VERSION,
            scope,
            device = TvDevice(env.deviceName, model),
            encode = { webp(it) },
            // For the tests, which have no GPU.
            pictureLimitMs = Environment.GetEnvironmentVariable("QUAY_PICTURE_LIMIT_MS")?.toDoubleOrNull() ?: PICTURE_LIMIT_MS,
        )
        // First, so that it hears what goes wrong from here on.
        telemetry.startSaved()
        reports = telemetry
        TimeZone.useAsDefault(env.timeZone, env.utcOffsetMinutes)
        val profiles = ActiveProfileHost(CoroutineScope(SupervisorJob() + Dispatchers.Default + failures))
        auth = TizenAuth(profiles, QuayConnectionFactory(data), ProfileStore(data), ServerAddress(data), env.deviceName.orEmpty())
        uiStates = FileUiStateStorage(data)
        language = LanguageSettings(FileLanguageStore(data, scope))
        val texts = Path.Combine(env.cacheDir ?: data, "translations")
        // Only the tests name another server.
        val server = Environment.GetEnvironmentVariable("QUAY_TRANSLATIONS_URL")
        translations = if (server == null) TvTranslations(texts, scope) else TvTranslations(texts, scope, server)
        installImageLoader(Path.Combine(env.cacheDir ?: data, "images"))
        scope.launch { profiles.syncWhileInUse(shown) { host.log(LOG_WARN, "quay: could not pause or resume the sync: ${describe(it)}") } }
        scope.launch { telemetry.follow(auth.state) }
        scope.launch { shown.collect { Usage.appShown(it) } }
        scope.launch { auth.state.collect { host.log(LOG_INFO, "quay: ${describe(it)}") } }
    }

    /** From any thread. */
    fun appEvent(event: Int) {
        if (event == APP_HIDDEN) shown.value = false
        if (event == APP_SHOWN) shown.value = true
    }

    /** Without names, addresses and codes: anyone who may read the TV's log can read it. */
    private fun describe(state: TizenAuthState): String = when (state) {
        TizenAuthState.Starting -> "starting"
        is TizenAuthState.ChoosingProfile -> "choosing a profile"
        is TizenAuthState.SignedOut -> if (state.askServer) "asking for the server" else "showing a code"
        is TizenAuthState.SignedIn -> "signed in"
    }

    companion object {
        private var running: QuayApplication? = null

        /** Those of [running], or of one that couldn't be made. */
        @Volatile
        var reports: TizenTelemetry? = null

        /** On the thread that draws, like every call of the host. */
        fun of(env: SceneEnvironment, model: String?): QuayApplication {
            val app = running ?: made(env, model).also { running = it }
            app.host = env.host
            // Between two scenes nobody hears that the app is shown again. If it isn't, the host says so next.
            app.shown.value = true
            return app
        }

        private fun made(env: SceneEnvironment, model: String?): QuayApplication = try {
            QuayApplication(env, model)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            reports?.failedToStart(e)
            throw e
        }
    }
}

/** The Compose UI; Back and the media keys go to [QuayTizenRemote], which knows what they do in Quay. */
private class QuayContent(env: SceneEnvironment, content: @Composable (QuayTizenRemote) -> Unit) : SkiaContent {
    private val remote = QuayTizenRemote({ env.host.exit() }, { env.host.openBrowser(it) })
    private val compose = ComposeContent(env, onLowMemory = ::emptyImageCache) { content(remote) }

    override fun resize(width: Int, height: Int, density: Float) = compose.resize(width, height, density)

    override fun draw(canvas: Canvas, timeNanos: Long): Boolean = compose.draw(canvas, timeNanos)

    override fun spareTime() = compose.spareTime()

    override fun key(event: SceneKey): Boolean {
        val name = KEY_NAMES[event.key] ?: return compose.key(event)
        // Once a press, when it begins, as the browser app does. The host must not see the release as unused: it would leave.
        if (event.action == 0 && !event.isRepeat) remote.onKey(name)
        return true
    }

    override fun playerState(state: ScenePlayerState) = compose.playerState(state)

    override fun textInput(state: SceneTextInputState) = compose.textInput(state)

    override fun appEvent(event: Int) = compose.appEvent(event)

    override fun dispose() = compose.dispose()

    private companion object {
        /** tvs_key to the names [QuayTizenRemote] knows. The host maps several of the TV's names to one tvs_key. */
        val KEY_NAMES: Map<Int, String> = mapOf(
            6 to "XF86Back",
            9 to "XF86PlayBack",
            10 to "XF86AudioPlay",
            11 to "XF86AudioPause",
            12 to "XF86AudioStop",
            13 to "XF86AudioRewind",
            14 to "XF86AudioForward",
        )
    }
}
