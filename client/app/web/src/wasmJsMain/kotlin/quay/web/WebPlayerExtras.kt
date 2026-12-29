package quay.web

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import quay.ui.i18n.quayString
import quay.ui.player.ConnectPlayerPanel
import quay.ui.player.PlayerElsewhere
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerSession
import quay.ui.player.videoElement
import quay.ui.resources.Res
import quay.ui.resources.player_playing_cast
import quay.ui.resources.player_playing_on
import quay.ui.resources.player_playing_pip
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.TvPlayerDock
import quay.web.cast.BrowserCast
import quay.web.cast.BrowserPictureInPicture
import quay.web.cast.CastMedia
import quay.web.cast.PictureInPictureButton
import quay.web.cast.rememberBrowserCast
import quay.web.cast.rememberBrowserPictureInPicture
import kotlin.js.ExperimentalWasmJsInterop

/** The browser player's picture in picture, and Quay Connect with Cast among its receivers. */
internal class WebPlayerExtras(
    private val session: PlayerSession,
    private val dock: TvPlayerDock,
    private val pip: BrowserPictureInPicture,
    private val cast: BrowserCast,
    private val connect: WebConnect,
    /** Whether this is the TV app, where Back docks the playing video rather than closing the player. */
    private val tv: Boolean,
) : PlayerExtras {
    override val videoOnly: Boolean get() = dock.docked

    private val canFloat: Boolean
        get() = !casting && session.status.let { it.playing || (it.loading && it.playWhenReady) }

    override fun dockOnBack(): Boolean {
        if (!tv || !canFloat) return false
        dock.dock()
        return true
    }

    override val elsewhere: PlayerElsewhere?
        get() = when {
            casting -> PlayerElsewhere(
                label = {
                    cast.deviceName?.let { quayString(Res.string.player_playing_on, it) }
                        ?: quayString(Res.string.player_playing_cast)
                },
                icon = Icons.Rounded.CastConnected,
                playing = !cast.remotePaused,
                togglePlay = cast::togglePlay,
            )

            pip.isActive -> PlayerElsewhere({
                quayString(Res.string.player_playing_pip)
            }, Icons.Rounded.PictureInPictureAlt)

            else -> null
        }

    override val hasConnect: Boolean get() = true

    /**
     * Whether Google Cast plays the video, while the page's own player waits paused. Only a session picked in this
     * tab: one the SDK joined from another Quay tab plays that tab's video.
     */
    val casting: Boolean get() = cast.isConnected && cast.pickedHere

    /** The Connect bar's list; its Google Cast row opens the same picker, whose session this player then takes. */
    @Composable
    override fun ColumnScope.ConnectPanel(close: () -> Unit) {
        ConnectPlayerPanel(connect.connect, connect.cast, close)
    }

    @Composable
    override fun RowScope.Actions() {
        if (!casting && (canFloat || pip.isActive)) PictureInPictureButton(pip)
    }
}

/**
 * Gives [session] picture in picture and Cast: casting pauses the page and resumes where the receiver left off. With
 * a Cast session already running, the video goes there as soon as it plays.
 */
@OptIn(ExperimentalWasmJsInterop::class)
@Composable
internal fun rememberWebPlayerExtras(session: PlayerSession, connect: WebConnect, dock: TvPlayerDock): WebPlayerExtras {
    // The <video> exists once the stream has opened; look again when it shows frames.
    val video = remember(session, session.showsVideo) { session.videoElement() }
    val pip = rememberBrowserPictureInPicture(video)
    val cast = rememberBrowserCast(
        media = {
            session.streamUrl?.let { url ->
                CastMedia(url, session.title, session.episode, startSeconds = session.positionMs / MILLIS_PER_SECOND)
            }
        },
        onStart = {
            pip.exit()
            session.pause()
        },
        onEnd = { seconds -> session.seekTo((seconds * MILLIS_PER_SECOND).toLong()) },
    )
    // A session that ran before this player opened (started from the Connect bar, say) takes the video once it plays.
    LaunchedEffect(cast, session) {
        snapshotFlow { cast.isConnected && cast.pickedHere && session.showsVideo }.first { it }
        cast.join()
    }
    val tv = LocalTvMode.current
    return remember(session, dock, pip, cast, connect, tv) { WebPlayerExtras(session, dock, pip, cast, connect, tv) }
}

private const val MILLIS_PER_SECOND = 1_000.0
