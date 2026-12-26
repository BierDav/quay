package quay.ui.shared.tv

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/** The docked player's width, and its gap to the screen's corner (overscan-safe on a TV). */
private val DockWidth = 320.dp
private val DockMargin = 32.dp
private const val DOCK_ASPECT = 16f / 9f

/**
 * What plays on a TV while its pages are browsed: the player full screen, or docked small in a corner, where it plays
 * on with sound while the remote moves through the pages. [TvPlayerDockHost] lays it out; the TV's sidebar shows a
 * "Now playing" entry for it ([nowPlayingActions]).
 */
@Stable
class TvPlayerDock(
    /** Stops playback for good, such as when the user holds OK on "Now playing"; the host then calls [ended]. */
    private val onStop: () -> Unit = {},
) {
    /** The title of what plays, shown by "Now playing"; null while nothing plays. */
    var title by mutableStateOf<String?>(null)
        private set

    /** Whether the player fills the screen; otherwise, while something plays, it is docked. */
    var full by mutableStateOf(false)
        private set

    /** Whether the player plays docked in a corner while the pages are browsed. */
    val docked: Boolean get() = title != null && !full

    /** [title] starts playing, full screen; it replaces whatever played. */
    fun show(title: String) {
        this.title = title
        full = true
    }

    /** Docks the player in the corner: what leaving the player does while it plays. */
    fun dock() {
        if (title != null) full = false
    }

    /** Brings the docked player back full screen. */
    fun expand() {
        if (title != null) full = true
    }

    /** Stops what plays. */
    fun stop() = onStop()

    /** Nothing plays any more: the player has closed. */
    fun ended() {
        title = null
        full = false
    }
}

/** The TV app's docked player, where the pages are under a [TvPlayerDockHost]. */
@Suppress("CompositionLocalAllowlist") // The app's shell leaves Back to the player around it while that plays docked.
internal val LocalTvPlayerDock = staticCompositionLocalOf<TvPlayerDock?> { null }

/** A preview must leave the decoder and audio to the player even while it plays in a corner. */
@Composable
fun tvPlayerOpen(): Boolean = LocalTvPlayerDock.current?.title != null

/**
 * The TV app's [content] with [dock]'s [player] over it: full screen, where the player has the remote, or docked in the
 * bottom corner, where it never takes focus and the remote moves through [content] as if it weren't there. While it is
 * docked, Back where [content] has nothing left to go back to (where it would leave the app) and the remote's
 * Play/Pause bring it back full screen. In picture in picture ([pip]) the player fills the window.
 */
@Composable
fun TvPlayerDockHost(
    dock: TvPlayerDock,
    player: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    pip: Boolean = false,
    content: @Composable () -> Unit,
) {
    val browse = remember { FocusRequester() }
    val full = dock.full
    // Registered before the pages' own handlers, so it gets only the Back none of them wants.
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    NavigationBackHandler(back, isBackEnabled = dock.docked && !pip, onBackCompleted = dock::expand)
    ReturnFocusToPages(dock, browse)
    ExpandOnRemoteKeys(dock)
    Box(
        modifier.fillMaxSize().onPreviewKeyEvent { event ->
            val expand = dock.docked && event.type == KeyEventType.KeyDown && event.key in ExpandKeys
            if (expand) dock.expand()
            expand
        },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .focusRequester(browse)
                // Under the full screen player the pages take no focus, not even from their own requests.
                .focusProperties { if (full) onEnter = { cancelFocusChange() } }
                // Back from the player, the item that had focus before it opened has it again.
                .focusRestorer()
                .focusGroup(),
        ) { CompositionLocalProvider(LocalTvPlayerDock provides dock) { content() } }
        if (dock.title != null) {
            // One place in the tree whatever its size, so the video plays on as it docks and expands.
            Box(playerFrame(full || pip).focusGroup()) { player() }
        }
    }
}

/**
 * Back on the TV app's sidebar screens, while no page is open over them ([enabled]): [onBack] returns to Home from
 * another screen, and at Home ([atHome]) moves focus to the sidebar. At Home it leaves Back alone once the sidebar has
 * focus ([sidebarFocused]), where Back leaves the app, and while [dock]'s player plays docked, where Back brings it
 * back full screen at once ([TvPlayerDockHost]) wherever focus is.
 */
@Composable
fun TvSidebarBackHandler(
    enabled: Boolean,
    atHome: Boolean,
    sidebarFocused: Boolean,
    dock: TvPlayerDock?,
    onBack: () -> Unit,
) {
    val back = rememberNavigationEventState(NavigationEventInfo.None)
    val wanted = enabled && (!atHome || (!sidebarFocused && dock?.docked != true))
    NavigationBackHandler(back, isBackEnabled = wanted, onBackCompleted = onBack)
}

/** The remote's keys that bring the docked player back full screen, as key events and as [TvRemote] has them. */
private val ExpandKeys = setOf(Key.MediaPlayPause, Key.MediaPlay)
private val ExpandRemoteKeys = setOf(RemoteMediaKey.PLAY_PAUSE, RemoteMediaKey.PLAY)

/**
 * Brings [dock]'s player back on the same keys where the host takes them before Compose and hands them to a [TvRemote],
 * as the browser app on a TV does: they never come as key events there.
 */
@Composable
private fun ExpandOnRemoteKeys(dock: TvPlayerDock) {
    val remote = LocalTvRemote.current ?: return
    DisposableEffect(remote, dock) {
        remote.onMediaKey = { key ->
            val expand = dock.docked && key in ExpandRemoteKeys
            if (expand) dock.expand()
            expand
        }
        onDispose { remote.onMediaKey = null }
    }
}

/** Full screen, the player keeps the remote's focus; docked, focus never enters it. */
private fun BoxScope.playerFrame(full: Boolean): Modifier = if (full) {
    Modifier.fillMaxSize().focusProperties { onExit = { cancelFocusChange() } }
} else {
    Modifier
        .align(Alignment.BottomEnd)
        .padding(DockMargin)
        .width(DockWidth)
        .aspectRatio(DOCK_ASPECT)
        .shadow(16.dp, DockShape)
        .clip(DockShape)
        .focusProperties {
            canFocus = false
            onEnter = { cancelFocusChange() }
        }
}

private val DockShape = RoundedCornerShape(12.dp)

/** Once the player docks or closes, focus goes back into the pages, to the item that had it before it opened. */
@Composable
private fun ReturnFocusToPages(dock: TvPlayerDock, pages: FocusRequester) {
    var wasFull by remember { mutableStateOf(false) }
    var fromRail by remember { mutableStateOf(false) }
    val full = dock.full
    val host = LocalTvFocusHost.current
    LaunchedEffect(full) {
        if (full) {
            wasFull = true
            // The player takes the focus only after this.
            fromRail = host?.rail?.hasFocus == true
        } else if (wasFull) {
            wasFull = false
            // A frame on, once the player has let focus go.
            withFrameNanos {}
            // The page on top knows its own item. The group of all pages only knows that a page had focus, not which
            // item in it, and would start at the first one, on the rail.
            val back = if (fromRail) host?.rail?.enter() else host?.restorePage?.invoke()
            if (back != true) runCatching { pages.requestFocus() }
        }
    }
}

/**
 * What "Now playing" does with the remote: OK brings [dock]'s player back full screen, and holding OK stops it;
 * [afterStop] then moves focus on from the entry, which goes with the player.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.nowPlayingActions(
    dock: TvPlayerDock,
    interactionSource: MutableInteractionSource,
    afterStop: () -> Unit = {},
): Modifier = combinedClickable(
    interactionSource = interactionSource,
    indication = null,
    onLongClick = {
        dock.stop()
        afterStop()
    },
    onClick = dock::expand,
)
