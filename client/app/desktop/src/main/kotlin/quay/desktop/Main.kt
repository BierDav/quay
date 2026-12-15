package quay.desktop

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import quay.data.di.ActiveProfileHost
import quay.ui.shared.QuayApp
import quay.ui.shared.QuaySession
import quay.ui.shared.home.HomeViewModel
import quay.ui.shared.screens.SharedLoadingScreen
import quay.ui.shared.screens.SharedSignInScreen
import quay.ui.theme.QuayTheme
import java.awt.RenderingHints
import java.awt.Taskbar
import java.awt.geom.Arc2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicBoolean
import java.awt.Color as AwtColor

private fun buildQuayDockIcon(size: Int = 512): BufferedImage {
    val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = img.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    val pad = size * 0.098
    val box = size - pad * 2
    // RoundRectangle2D arcw/arch are diameters (2 * corner radius); 0.45 == 22.5% macOS icon radius.
    val arc = box * 0.45
    g.color = AwtColor(0x0A, 0x0A, 0x0C)
    g.fill(RoundRectangle2D.Double(pad, pad, box, box, arc, arc))
    val scale = box / 108.0
    g.color = AwtColor(0xF2, 0x5C, 0x7A)
    val r = 21.0 * scale
    g.fill(Arc2D.Double(pad + 28.0 * scale, pad + (51.75 - 21.0) * scale, r * 2, r * 2, 0.0, 180.0, Arc2D.CHORD))
    g.fill(Arc2D.Double(pad + 38.0 * scale, pad + (56.25 - 21.0) * scale, r * 2, r * 2, 180.0, 180.0, Arc2D.CHORD))
    g.dispose()
    return img
}

@Suppress("LongMethod")
fun main(args: Array<String>) {
    System.setProperty("apple.awt.application.name", "Quay")
    nucleusApplication(args = args) {
        val windowState = rememberWindowState(size = DpSize(1280.dp, 820.dp))
        val driverFactory = remember { DatabaseDriverFactory() }
        val hostScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
        val shutdownScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
        val closing = remember { AtomicBoolean(false) }
        val profileHost = remember(hostScope) { ActiveProfileHost(scope = hostScope) }
        val desktopAuth = remember(profileHost, driverFactory) { DesktopAuth(profileHost, driverFactory) }

        LaunchedEffect(Unit) {
            runCatching {
                if (Taskbar.isTaskbarSupported() && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE)) {
                    Taskbar.getTaskbar().iconImage = buildQuayDockIcon()
                }
            }
        }
        LaunchedEffect(desktopAuth) { desktopAuth.start() }

        val searchRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
        QuayTheme {
            val baseTitleBarStyle = rememberMaterialTitleBarStyle(MaterialTheme.colorScheme)
            val titleBarStyle = remember(baseTitleBarStyle) {
                baseTitleBarStyle.copy(
                    metrics = baseTitleBarStyle.metrics.copy(height = 52.dp),
                    colors = baseTitleBarStyle.colors.copy(
                        background = Color.Transparent,
                        inactiveBackground = Color.Transparent,
                    ),
                )
            }
            MaterialDecoratedWindow(
                onCloseRequest = {
                    if (closing.compareAndSet(false, true)) {
                        shutdownScope.launch {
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
                    val search = desktopAuth.state.value is DesktopAuthState.SignedIn && event.key == Key.F &&
                        event.isMetaPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed
                    if (search && event.type == KeyEventType.KeyDown) searchRequests.tryEmit(Unit)
                    search
                },
            ) {
                val authState by desktopAuth.state.collectAsStateWithLifecycle()
                val scope = rememberCoroutineScope()
                val snackbarHostState = remember { SnackbarHostState() }
                val startWindowDrag: () -> Unit = { nucleusWindow.unsafe.taoWindow?.dragWindow() }

                Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    when (val auth = authState) {
                        DesktopAuthState.Starting -> SharedLoadingScreen()

                        is DesktopAuthState.SignedOut -> {
                            SharedSignInScreen(
                                server = auth.server,
                                error = auth.error,
                                waitingForBrowser = auth.waitingForBrowser,
                                onSignIn = { server -> scope.launch { desktopAuth.signInWithBrowser(server) } },
                            )
                        }

                        is DesktopAuthState.SignedIn -> {
                            val viewModel = remember(profileHost) { HomeViewModel(profileHost.libraryRepository) }
                            val session = QuaySession(
                                name = auth.name,
                                server = auth.server,
                                store = auth.store,
                                library = profileHost.libraryRepository,
                                error = auth.error,
                            )
                            val platform = remember(auth.store, desktopAuth, hostScope) {
                                DesktopPlatformBridge(desktopAuth, auth.store, hostScope, scope) { message ->
                                    snackbarHostState.showSnackbar(message)
                                }
                            }
                            DesktopOverscroll { overscroll, endPan ->
                                DesktopBack(
                                    nucleusWindow.unsafe.taoWindow?.nsWindowHandle,
                                    edgeWidth = 128f,
                                    onTrackpadCapture = endPan,
                                ) { backInput ->
                                    QuayApp(
                                        homeViewModel = viewModel,
                                        session = session,
                                        platform = platform,
                                        onSignOut = { scope.launch { desktopAuth.signOut() } },
                                        modifier = backInput,
                                        applyTheme = false,
                                        railWidth = 92.dp,
                                        railTopPadding = 56.dp,
                                        railModifier = Modifier.windowDragArea(startWindowDrag),
                                        searchRequests = searchRequests,
                                        desktopContentModifier = overscroll,
                                    )
                                }
                            }
                        }
                    }
                    MaterialTitleBar(
                        modifier = Modifier
                            .width(92.dp)
                            .height(48.dp)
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

private fun Modifier.windowDragArea(onDrag: () -> Unit): Modifier = pointerInput(onDrag) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = true)
        onDrag()
    }
}
