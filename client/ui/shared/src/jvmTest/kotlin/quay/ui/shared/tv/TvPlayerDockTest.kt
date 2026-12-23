package quay.ui.shared.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.NavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventState
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The TV's player docked in a corner of the pages ([TvPlayerDockHost]): it never takes the remote's focus, and "Now
 * playing", Back at the app's root and Play/Pause bring it back full screen. The player here stands in for Android's:
 * a [TvRemoteScope] that docks the player on Back and asks for focus as the real one does.
 */
@OptIn(ExperimentalTestApi::class)
class TvPlayerDockTest {
    private val screenshots = File(System.getProperty("quay.screenshotDir") ?: "build/screenshots").apply { mkdirs() }

    @Test
    fun `the docked player never takes focus from the pages`() = dockTest { harness ->
        focus("play")
        harness.dock.show("Big Buck Bunny")
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        capture("tv-dock-full")

        // Full screen, the player keeps the remote: the pages under it take focus neither from the D-pad nor
        // from their own requests.
        repeat(3) { press(Key.DirectionLeft) }
        press(Key.DirectionUp)
        harness.pageGrab++
        waitForIdle()
        assertEquals("Pause", focusedLabel(), "the full screen player keeps focus")

        // Leaving the player docks it; focus goes back to the item that opened it.
        harness.remote.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Play" }
        assertTrue(harness.dock.docked)
        capture("tv-dock-docked")

        // The player asks for focus again, as the real one does each time it shows: it doesn't get it.
        harness.playerGrab++
        waitForIdle()
        assertEquals("Play", focusedLabel())

        // The D-pad moves through the pages only, also towards the corner the player sits in.
        val visited = mutableListOf<String>()
        listOf(Key.DirectionDown, Key.DirectionRight, Key.DirectionRight, Key.DirectionDown, Key.DirectionRight)
            .forEach {
                press(it)
                visited += focusedLabel()
            }
        assertFalse("Pause" in visited, "focus went into the docked player: $visited")
        assertTrue(visited.all { it in harness.pageLabels }, "focus left the pages: $visited")
        assertTrue(harness.dock.docked, "moving through the pages leaves the player docked")
        capture("tv-dock-browsing")
    }

    @Test
    fun `OK on Now playing brings the player back full screen`() = dockTest { harness ->
        harness.dock.show("Big Buck Bunny")
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        harness.remote.back()
        waitUntil(timeoutMillis = 5_000) { harness.dock.docked && focusedLabel() != "Pause" }

        focus("now-playing")
        assertEquals("Now playing: Big Buck Bunny", focusedLabel())
        capture("tv-dock-now-playing")
        press(Key.DirectionCenter)
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        assertTrue(harness.dock.full)
        capture("tv-dock-expanded")
    }

    @Test
    fun `holding OK on Now playing stops the player`() = dockTest { harness ->
        harness.dock.show("Big Buck Bunny")
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        harness.remote.back()
        waitUntil(timeoutMillis = 5_000) { harness.dock.docked && focusedLabel() != "Pause" }

        focus("now-playing")
        onRoot().performKeyInput { keyDown(Key.DirectionCenter) }
        mainClock.advanceTimeBy(1_500)
        onRoot().performKeyInput { keyUp(Key.DirectionCenter) }
        waitForIdle()
        assertEquals(1, harness.stops)
        assertNull(harness.dock.title)
        assertFalse(harness.dock.full, "stopping it doesn't bring the player back")
    }

    @Test
    fun `Back where the app would close brings the docked player back`() = dockTest { harness ->
        harness.titleOpen = true
        focus("play")
        harness.dock.show("Big Buck Bunny")
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        harness.remote.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Play" }

        // A title page is open: Back closes it, as without the player.
        harness.back.back()
        waitForIdle()
        assertFalse(harness.titleOpen, "Back closed the page first")
        assertTrue(harness.dock.docked)

        // At the root Back would leave the app: it brings the player back instead.
        harness.back.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        assertTrue(harness.dock.full)
        assertEquals(0, harness.exits, "the app stayed open")
    }

    @Test
    fun `Back at Home brings the docked player back at once, not focus to the sidebar first`() = dockTest { harness ->
        focus("play")
        harness.dock.show("Big Buck Bunny")
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        harness.remote.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Play" }

        // Focus is in Home's content: one Back brings the player back.
        harness.back.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        assertTrue(harness.dock.full)
        assertEquals(0, harness.sidebarVisits, "Back went to the sidebar first")
    }

    @Test
    fun `Back at Home moves focus to the sidebar while nothing plays`() = dockTest { harness ->
        focus("play")
        harness.back.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Home" }
        assertEquals(1, harness.sidebarVisits)
    }

    @Test
    fun `Play and Pause bring the docked player back`() = dockTest { harness ->
        focus("play")
        harness.dock.show("Big Buck Bunny")
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        harness.remote.back()
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Play" }
        press(Key.DirectionDown)

        press(Key.MediaPlayPause)
        waitUntil(timeoutMillis = 5_000) { focusedLabel() == "Pause" }
        assertTrue(harness.dock.full)
        assertEquals(0, harness.playerToggles, "the key brought the player back without pausing it")

        // Full screen, the key is the player's again.
        press(Key.MediaPlayPause)
        assertEquals(1, harness.playerToggles)
        assertTrue(harness.dock.full)
    }

    @Test
    fun `Play and Pause bring the docked player back where the host takes them before Compose`() {
        for (key in listOf(RemoteMediaKey.PLAY_PAUSE, RemoteMediaKey.PLAY)) {
            runDesktopComposeUiTest(960, 540) {
                // As in the browser and on Tizen: one remote for the pages and the player, which hears its media keys.
                val remote = TvRemote()
                val dock = TvPlayerDock()
                val heard = mutableListOf<RemoteMediaKey>()
                setContent {
                    TvRemoteScope(remote, onExit = {}) {
                        TvPlayerDockHost(
                            dock,
                            player = { LaunchedEffect(remote) { remote.mediaKeys.collect { heard += it } } },
                        ) { Button(onClick = {}) { Text("Play") } }
                    }
                }
                dock.show("Big Buck Bunny")
                waitForIdle()
                dock.dock()
                waitForIdle()

                remote.press(RemoteMediaKey.PAUSE)
                waitForIdle()
                assertTrue(dock.docked, "Pause leaves it docked")
                assertEquals(listOf(RemoteMediaKey.PAUSE), heard)

                remote.press(key)
                waitForIdle()
                assertTrue(dock.full, "$key brings it back")
                assertEquals(listOf(RemoteMediaKey.PAUSE), heard, "$key doesn't reach the player")

                // Full screen, the key is the player's again.
                remote.press(key)
                waitForIdle()
                assertEquals(listOf(RemoteMediaKey.PAUSE, key), heard)
            }
        }
    }

    private class Harness {
        val remote = TvRemote()
        val back = RootBack()
        var stops = 0
        var exits = 0
        var sidebarVisits = 0
        var playerToggles = 0
        val dock: TvPlayerDock = TvPlayerDock(onStop = {
            stops++
            ended()
        })
        var titleOpen by mutableStateOf(false)
        var pageGrab by mutableIntStateOf(0)
        var playerGrab by mutableIntStateOf(0)
        val pageLabels = setOf("Now playing: Big Buck Bunny", "Home", "Search", "Play", "Trailer", "More like this")

        private fun ended() = dock.ended()
    }

    private fun dockTest(body: ComposeUiTest.(Harness) -> Unit) = runDesktopComposeUiTest(960, 540) {
        val harness = Harness()
        setContent { DockApp(harness) }
        waitForIdle()
        body(harness)
    }

    @Composable
    private fun DockApp(harness: Harness) {
        val owner = rememberNavigationEventDispatcherOwner(parent = null)
        DisposableEffect(owner) {
            owner.navigationEventDispatcher.addInput(harness.back)
            onDispose { owner.navigationEventDispatcher.removeInput(harness.back) }
        }
        MaterialTheme(colorScheme = darkColorScheme()) {
            CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides owner) {
                TvPlayerDockHost(harness.dock, player = { FakePlayer(harness) }) { Pages(harness) }
            }
        }
    }

    /**
     * A TV app's pages: a sidebar with "Now playing" over Home and Search, and a title page's buttons. Back at Home
     * goes through the TV app's own [TvSidebarBackHandler].
     */
    @Composable
    private fun Pages(harness: Harness) {
        val dock = harness.dock
        val pageFocus = remember { FocusRequester() }
        LaunchedEffect(harness.pageGrab) { if (harness.pageGrab > 0) runCatching { pageFocus.requestFocus() } }
        // Stands in for the title page's Back, which closes it.
        val title = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(title, isBackEnabled = harness.titleOpen, onBackCompleted = {
            harness.titleOpen = false
        })
        val home = remember { FocusRequester() }
        var sidebarFocused by remember { mutableStateOf(false) }
        TvSidebarBackHandler(!harness.titleOpen, atHome = true, sidebarFocused = sidebarFocused, dock = dock) {
            harness.sidebarVisits++
            runCatching { home.requestFocus() }
        }
        Row(Modifier.fillMaxSize().background(Color(0xFF101418)).padding(32.dp)) {
            Column(
                Modifier.onFocusChanged { sidebarFocused = it.hasFocus },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                dock.title?.let { NowPlaying(dock, it) }
                PageButton("Home", Modifier.focusRequester(home))
                PageButton("Search")
            }
            Column(Modifier.padding(start = 48.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    if (harness.titleOpen) "Big Buck Bunny" else "Home",
                    style = MaterialTheme.typography.headlineLarge,
                    color = Color.White,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PageButton("Play", Modifier.testTag("play").focusRequester(pageFocus))
                    PageButton("Trailer")
                }
                Row(Modifier.padding(top = 220.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PageButton("More like this")
                }
            }
        }
    }

    /** A page's button, ringed in white while it has focus so the screenshots show where focus is. */
    @Composable
    private fun PageButton(label: String, modifier: Modifier = Modifier) {
        val interaction = remember { MutableInteractionSource() }
        val focused by interaction.collectIsFocusedAsState()
        Button(
            onClick = {},
            modifier = modifier,
            interactionSource = interaction,
            border = if (focused) BorderStroke(3.dp, Color.White) else null,
        ) { Text(label) }
    }

    @Composable
    private fun NowPlaying(dock: TvPlayerDock, title: String) {
        val interaction = remember { MutableInteractionSource() }
        val focused by interaction.collectIsFocusedAsState()
        Box(
            Modifier
                .testTag("now-playing")
                .clip(CircleShape)
                .background(if (focused) Color.White else Color(0x33FFFFFF))
                .nowPlayingActions(dock, interaction)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Text("Now playing: $title", color = if (focused) Color.Black else Color.White)
        }
    }

    /**
     * Stands in for Android's player: a [TvRemoteScope] whose Back handler docks the player, a Pause button it
     * focuses each time it shows, and the media key toggling play while it is full screen.
     */
    @Composable
    private fun FakePlayer(harness: Harness) {
        val dock = harness.dock
        val pause = remember { FocusRequester() }
        LaunchedEffect(harness.playerGrab) { runCatching { pause.requestFocus() } }
        TvRemoteScope(
            harness.remote,
            onExit = dock::dock,
            active = dock.full,
            modifier = Modifier.onPreviewKeyEvent { event ->
                val toggle = event.key == Key.MediaPlayPause && event.type == KeyEventType.KeyDown
                if (toggle) harness.playerToggles++
                toggle
            },
        ) {
            // As the real player's: always on, it docks the player when nothing in it is left to close.
            val back = rememberNavigationEventState(NavigationEventInfo.None)
            NavigationBackHandler(back, isBackEnabled = true, onBackCompleted = dock::dock)
            Box(
                Modifier.fillMaxSize().background(
                    Brush.linearGradient(listOf(Color(0xFF2E7D32), Color(0xFF1565C0), Color(0xFF6A1B9A))),
                ).focusable(),
            ) {
                if (dock.full) {
                    Button(onClick = {}, Modifier.align(Alignment.BottomCenter).padding(32.dp).focusRequester(pause)) {
                        Text("Pause")
                    }
                } else {
                    Text("Big Buck Bunny", Modifier.align(Alignment.BottomStart).padding(8.dp), color = Color.White)
                }
            }
        }
    }

    /** The activity's Back, at the app's root. */
    private class RootBack : NavigationEventInput() {
        fun back() = dispatchOnBackCompleted()
    }

    private fun ComposeUiTest.focus(tag: String) {
        onNodeWithTag(tag).requestFocus()
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.focusedLabel(): String {
        val node = onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull() ?: return ""
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            ?: node.children.firstNotNullOfOrNull { child ->
                child.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            }.orEmpty()
    }

    private fun ComposeUiTest.capture(name: String) {
        val png = Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        File(screenshots, "$name.png").writeBytes(requireNotNull(png).bytes)
    }
}
