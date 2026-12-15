package quay.web

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import quay.ui.player.PlayerExtras
import quay.ui.player.PlayerSession
import quay.ui.player.videoElement
import quay.web.cast.BrowserCast
import quay.web.cast.BrowserPictureInPicture
import quay.web.cast.CastButton
import quay.web.cast.CastMedia
import quay.web.cast.PictureInPictureButton
import quay.web.cast.rememberBrowserCast
import quay.web.cast.rememberBrowserPictureInPicture
import kotlin.js.ExperimentalWasmJsInterop

/** The browser player's picture in picture and Cast. */
private class WebPlayerExtras(private val pip: BrowserPictureInPicture, private val cast: BrowserCast) : PlayerExtras {
    override val videoElsewhere: String?
        get() = when {
            cast.isConnected -> cast.deviceName?.let { "Playing on $it" } ?: "Playing on a Cast device"
            pip.isActive -> "Playing in picture in picture"
            else -> null
        }

    @Composable
    override fun RowScope.Actions() {
        CastButton(cast)
        if (!cast.isConnected) PictureInPictureButton(pip)
    }
}

/** Gives [session] picture in picture and Cast: casting pauses the page and resumes where the receiver left off. */
@OptIn(ExperimentalWasmJsInterop::class)
@Composable
internal fun rememberWebPlayerExtras(session: PlayerSession): PlayerExtras {
    val pip = rememberBrowserPictureInPicture(remember(session) { session.videoElement() })
    val cast = rememberBrowserCast(
        media = {
            session.streamUrl?.let { url ->
                CastMedia(url, session.title, session.episode, startSeconds = session.positionMs / MILLIS_PER_SECOND)
            }
        },
        onStart = {
            pip.exit()
            if (session.player.isPlaying) session.togglePlay()
        },
        onEnd = { seconds -> session.seekTo((seconds * MILLIS_PER_SECOND).toLong()) },
    )
    return remember(pip, cast) { WebPlayerExtras(pip, cast) }
}

private const val MILLIS_PER_SECOND = 1_000.0
