package quay.desktop

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.powersync.DatabaseDriverFactory
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.window.material.MaterialDecoratedWindow
import dev.nucleusframework.window.material.MaterialTitleBar
import dev.nucleusframework.window.material.rememberMaterialTitleBarStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import quay.data.di.ActiveProfileHost
import quay.desktop.player.NowPlaying
import quay.desktop.player.TaoPlayerWindow
import quay.telemetry.MacTelemetry
import quay.telemetry.TelemetryAccount
import quay.telemetry.Usage
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.i18n.PreferencesLanguageStore
import quay.ui.player.fullscreenMotion
import quay.ui.player.rememberFullscreen
import quay.ui.shared.ForwardHistory
import quay.ui.shared.QuayApp
import quay.ui.shared.QuayRail
import quay.ui.shared.QuaySession
import quay.ui.shared.QuayUpdates
import quay.ui.shared.home.homeViewModel
import quay.ui.shared.restore.UiStateKeeper
import quay.ui.shared.restore.restorePlayback
import quay.ui.shared.restore.uiStateKey
import quay.ui.shared.screens.DeviceProfiles
import quay.ui.shared.screens.ProfileGate
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen
import java.awt.Taskbar
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.prefs.Preferences
import javax.imageio.ImageIO

/**
 * The packaged app already shows icon.icns, so replacing the Dock icon there makes it visibly swap after launch.
 * Only `gradle run` (a bare JVM with the Java icon) needs the bundled artwork set at runtime.
 */
private fun applyDevDockIcon() {
    val command = ProcessHandle.current().info().command().orElse("")
    if (".app/Contents/" in command) return
    if (!Taskbar.isTaskbarSupported() || !Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE)) return
    val icon = Thread.currentThread().contextClassLoader.getResourceAsStream("icon.png")?.use(ImageIO::read) ?: return
    Taskbar.getTaskbar().iconImage = icon
}

@OptIn(ExperimentalComposeUiApi::class)
@Suppress("LongMethod")
fun main(args: Array<String>) {
    System.setProperty("apple.awt.application.name", "Quay")
    // A trackpad pan ends as the fingers lift and Compose flings from its own velocity; the trackpad monitor
    // drops macOS's momentum, so Nucleus has none to wait for.
    System.setProperty("nucleus.tao.trackpadMomentumGraceMillis", "0")
    QuayUpdates.start(
        File(System.getProperty("user.home"), "Library/Application Support/Quay").path,
        System.getProperty("quay.version", "0.1.0"),
    )
    installImageCache()
    val telemetry = MacTelemetry(
        Preferences.userRoot().node("io/github/bierdav/quay/desktop"),
        System.getProperty("quay.version"),
    )
    telemetry.setup.startSaved()
    Usage.runsOn("macos", mapOf("os.name" to "macOS", "os.version" to System.getProperty("os.version")))
    nucleusApplication(args = args) {
        val windowState = rememberWindowState(size = DpSize(1280.dp, 820.dp))
        val driverFactory = remember { DatabaseDriverFactory() }
        val hostScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
        val shutdownScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
        val closing = remember { AtomicBoolean(false) }
        // The signed-in bridge, so closing the window can end playback (and its hold on downloads) first.
        val signedInPlatform = remember { AtomicReference<DesktopPlatformBridge?>(null) }
        // The open profile's saved UI, so quitting (closing the window, or the fleet's SIGTERM) saves where it stands.
        val signedInUiState = remember { AtomicReference<UiStateKeeper?>(null) }
        val uiStateStorage = remember { DesktopUiStateStorage() }
        SaveUiStateOnShutdown(signedInUiState)
        val profileHost = remember(hostScope) { ActiveProfileHost(scope = hostScope) }
        val desktopAuth = remember(profileHost, driverFactory) { DesktopAuth(profileHost, driverFactory) }

        LaunchedEffect(Unit) {
            runCatching { applyDevDockIcon() }
        }
        LaunchedEffect(desktopAuth) { desktopAuth.start() }
        LaunchedEffect(desktopAuth) { desktopAuth.keepAvatars() }
        LaunchedEffect(desktopAuth) { telemetry.setup.follow(desktopAuth.state.map { it.account() }) }
        LaunchedEffect(Unit) { DesktopDownloads.running.collect(MacBackground::setDownloading) }

        val languageSettings = remember {
            LanguageSettings(PreferencesLanguageStore(Preferences.userRoot().node("io/github/bierdav/quay/desktop")))
        }
        val searchRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        val playerWindow = remember { TaoPlayerWindow() }
        LocalizedQuayTheme(languageSettings) {
            val baseTitleBarStyle = rememberMaterialTitleBarStyle(MaterialTheme.colorScheme)
            val titleBarHeight = playerWindow.titleBarHeight
            val titleBarStyle = remember(baseTitleBarStyle, titleBarHeight) {
                baseTitleBarStyle.copy(
                    metrics = baseTitleBarStyle.metrics.copy(height = titleBarHeight + 4.dp),
                    colors = baseTitleBarStyle.colors.copy(
                        background = Color.Transparent,
                        inactiveBackground = Color.Transparent,
                    ),
                )
            }
            MaterialDecoratedWindow(
                onCloseRequest = {
                    if (closing.compareAndSet(false, true)) {
                        // Before the player closes for the downloads, so a restart opens it again.
                        signedInUiState.get()?.saveAndFreeze()
                        shutdownScope.launch {
                            if (DesktopDownloads.running.value) {
                                // A stream holds downloads back; the player ends while the window still draws.
                                withContext(Dispatchers.Main) { signedInPlatform.get()?.closePlayer() }
                                withTimeoutOrNull(PLAYER_CLOSE_TIMEOUT_MS) {
                                    DesktopDownloads.gate.activeStreams.first { it == 0 }
                                }
                            }
                            // Downloads go on with Quay hidden; showing it again (a Dock click) cancels quitting.
                            if (!MacBackground.hideUntilDownloadsFinish()) {
                                closing.set(false)
                                signedInUiState.get()?.thaw()
                                return@launch
                            }
                            try {
                                profileHost.close()
                            } finally {
                                withContext(Dispatchers.Main) { exitApplication() }
                                shutdownScope.cancel()
                            }
                        }
                    }
                },
                state = windowState,
                title = "Quay",
                minimumSize = DpSize(960.dp, 600.dp),
                titleBarStyle = titleBarStyle,
                onPreviewKeyEvent = { event ->
                    telemetry.interacted()
                    val search = desktopAuth.state.value is DesktopAuthState.SignedIn && event.key == Key.F &&
                        event.isMetaPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed
                    if (search && event.type == KeyEventType.KeyDown) searchRequests.tryEmit(Unit)
                    search
                },
            ) {
                LaunchedEffect(Unit) { QuayUpdates.opened() }
                val inUse = LocalWindowInfo.current.isWindowFocused
                LaunchedEffect(inUse) { Usage.appShown(inUse) }
                val authState by desktopAuth.state.collectAsStateWithLifecycle()
                val scope = rememberCoroutineScope()
                val snackbarHostState = remember { SnackbarHostState() }
                val startWindowDrag: () -> Unit = { nucleusWindow.unsafe.taoWindow?.dragWindow() }
                SideEffect {
                    playerWindow.attach { nucleusWindow.unsafe.taoWindow }
                    playerWindow.restButtonsCentered(QuayRail.Width)
                }
                val railTopPadding by railTopPadding(playerWindow)

                telemetry.Recorded(
                    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                        .onPointerEvent(PointerEventType.Move, PointerEventPass.Initial) {
                            playerWindow.pointerAt(it.changes.first().position, size)
                        }
                        .onPointerEvent(PointerEventType.Exit, PointerEventPass.Initial) { playerWindow.pointerLeft() },
                ) {
                    // Fade from the splash into sign-in or the app instead of cutting over.
                    updateTransition(authState, label = "auth").Crossfade(contentKey = { it::class }) { auth ->
                        when (auth) {
                            DesktopAuthState.Starting -> SharedLoadingScreen()

                            is DesktopAuthState.ChoosingProfile, is DesktopAuthState.SignedOut ->
                                DesktopSignIn(auth, desktopAuth, scope)

                            is DesktopAuthState.SignedIn -> {
                                val viewModel = homeViewModel(profileHost.libraryRepository)
                                val profiles by desktopAuth.profiles.collectAsStateWithLifecycle()
                                val profileActions = remember(scope) { desktopAuth.actions(scope) }
                                val session = QuaySession(
                                    name = auth.name,
                                    server = auth.server,
                                    store = auth.store,
                                    library = profileHost.libraryRepository,
                                    error = auth.error,
                                    profiles = DeviceProfiles(profiles, profileActions),
                                )
                                val platform = remember(auth.store, desktopAuth, hostScope) {
                                    DesktopPlatformBridge(desktopAuth, auth.store.profileId.value)
                                }
                                DisposableEffect(platform) {
                                    signedInPlatform.set(platform)
                                    onDispose { signedInPlatform.compareAndSet(platform, null) }
                                }
                                val uiState = remember(auth.server, auth.store) {
                                    UiStateKeeper(uiStateStorage, uiStateKey(auth.server, auth.store.profileId.value))
                                }
                                OpenUiState(uiState, signedInUiState, closing)
                                // The player open when Quay quit opens again, playing only after a quick restart.
                                LaunchedEffect(uiState, platform) {
                                    uiState.restorePlayback(auth.store, platform)?.request?.let(platform::play)
                                }
                                val connect = rememberDesktopConnect(platform, auth.store, hostScope)
                                val forward = remember { ForwardHistory() }
                                DesktopOverscroll { overscroll, trackpad ->
                                    DesktopBack(
                                        nucleusWindow.unsafe.taoWindow?.nsWindowHandle,
                                        edgeWidth = 128f,
                                        trackpad = trackpad,
                                        forward = forward,
                                    ) { backInput ->
                                        QuayApp(
                                            homeViewModel = viewModel,
                                            session = session,
                                            platform = platform,
                                            modifier = backInput,
                                            applyTheme = false,
                                            railTopPadding = railTopPadding,
                                            railModifier = Modifier.windowDragArea(startWindowDrag),
                                            searchRequests = searchRequests,
                                            forwardHistory = forward,
                                            contentModifier = overscroll,
                                            connect = connect.host,
                                            cast = connect.targets,
                                            uiState = uiState,
                                        )
                                        // Inside the back dispatcher, so the trackpad back swipe reaches the player.
                                        NowPlaying(
                                            platform,
                                            auth.store,
                                            desktopAuth,
                                            hostScope,
                                            playerWindow,
                                            connect,
                                            uiState,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    MaterialTitleBar(
                        modifier = Modifier
                            .width(playerWindow.titleBarWidth)
                            .height(titleBarHeight)
                            .align(Alignment.TopStart),
                        style = titleBarStyle,
                        backgroundContent = {},
                    ) {}
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(20.dp)
                            .align(Alignment.TopCenter)
                            .windowDragArea(startWindowDrag),
                    )
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }
}

private fun DesktopAuthState.account(): TelemetryAccount? = (this as? DesktopAuthState.SignedIn)?.let {
    TelemetryAccount(it.server, it.store.profileId.value, it.name, it.store.shareUsage.enabled)
}

private fun Modifier.windowDragArea(onDrag: () -> Unit): Modifier = pointerInput(onDrag) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = true)
        onDrag()
    }
}

/** In fullscreen the traffic lights live in macOS's strip, so the rail needn't make room for them. */
@Composable
private fun railTopPadding(window: TaoPlayerWindow): State<Dp> {
    val fullscreen = rememberFullscreen(window)
    return animateDpAsState(
        if (fullscreen.active) RAIL_FULLSCREEN_TOP_PADDING else RAIL_TOP_PADDING,
        fullscreenMotion(),
        label = "rail-top-padding",
    )
}

/** How long closing the window waits for the player to let go of downloads. */
private const val PLAYER_CLOSE_TIMEOUT_MS = 2_000L

/**
 * Room the navigation rail leaves above its items for the traffic lights, outside fullscreen: the lights rest
 * 18dp below the top, so the first item's indicator starts 18dp below their 12dp circles. The rail itself
 * already leaves 8dp above that indicator.
 */
private val RAIL_TOP_PADDING = 40.dp

/**
 * In fullscreen, the same gap above the first item's indicator as below the last item's label: the rail's
 * 12dp bottom spacer plus the 7.5dp an item leaves under its label but not above its indicator.
 */
private val RAIL_FULLSCREEN_TOP_PADDING = 19.5.dp

/** The profile picker, or signing in a profile, on the Mac: whichever [auth] asks for. */
@Composable
private fun DesktopSignIn(auth: DesktopAuthState, desktopAuth: DesktopAuth, scope: CoroutineScope) {
    when (auth) {
        is DesktopAuthState.ChoosingProfile ->
            ProfileGate(DeviceProfiles(auth.profiles, remember(scope) { desktopAuth.actions(scope) }), auth.error)

        is DesktopAuthState.SignedOut -> SharedSignInScreen(
            server = auth.server,
            error = auth.error,
            waitingForBrowser = auth.waitingForBrowser,
            onSignIn = { server -> scope.launch { desktopAuth.signInWithBrowser(server) } },
            onBack = if (auth.canGoBack) ({ scope.launch { desktopAuth.back() } }) else null,
        )

        else -> Unit
    }
}

/** How long the shutdown hook waits for the last save; the fleet waits 20 s before it kills Quay outright. */
private const val SHUTDOWN_SAVE_TIMEOUT_MS = 1_500L

/**
 * Saves [keeper]'s profile once more as the JVM ends (the fleet's SIGTERM, or the end of a quit that waited for
 * downloads), noting the exit as it happens. Bounded by [SHUTDOWN_SAVE_TIMEOUT_MS], as the process must end however
 * the disk is doing.
 */
@Composable
private fun SaveUiStateOnShutdown(keeper: AtomicReference<UiStateKeeper?>) {
    DisposableEffect(keeper) {
        val hook = Thread({
            val save = Thread({ keeper.get()?.saveAndFreeze() }, "quay-save-ui-state-write")
            save.isDaemon = true
            save.start()
            save.join(SHUTDOWN_SAVE_TIMEOUT_MS)
        }, "quay-save-ui-state")
        Runtime.getRuntime().addShutdownHook(hook)
        onDispose { runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
    }
}

/**
 * Makes [keeper] the open profile's in [open] while it is composed, for quitting to save. Quitting ([closing]), it
 * stays after the window's content goes, for the shutdown hook, which notes when the process ended.
 */
@Composable
private fun OpenUiState(keeper: UiStateKeeper, open: AtomicReference<UiStateKeeper?>, closing: AtomicBoolean) {
    DisposableEffect(keeper) {
        open.set(keeper)
        onDispose { if (!closing.get()) open.compareAndSet(keeper, null) }
    }
}
