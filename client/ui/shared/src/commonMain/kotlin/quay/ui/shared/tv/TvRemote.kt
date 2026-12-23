package quay.ui.shared.tv

import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Whether the shared screens run as a TV app: driven from across the room by a remote's D-pad, OK, Back and media
 * keys instead of a pointer. [TvRemoteScope] provides it; screens read it to keep focus where a remote can reach.
 */
@Suppress("CompositionLocalAllowlist") // Ambient like the density: every screen and the player read it.
val LocalTvMode = staticCompositionLocalOf { false }

/** The remote of the TV the app runs on, while [TvRemoteScope] shows it; null everywhere else. */
@Suppress("CompositionLocalAllowlist") // The player listens to the remote's media keys wherever it is shown.
val LocalTvRemote = staticCompositionLocalOf<TvRemote?> { null }

/** A media key on the remote that the player answers. */
enum class RemoteMediaKey {
    PLAY_PAUSE,
    PLAY,
    PAUSE,
    STOP,
    REWIND,
    FAST_FORWARD,
}

/**
 * The keys of a TV's remote that don't reach Compose as key events of their own: the platform's Back key and its
 * media keys. The host (the browser app on a Samsung TV, say) feeds them in; [TvRemoteScope] answers Back,
 * [TvPlayerDockHost] the keys that bring a docked player back, and the player listens to [mediaKeys].
 */
@Stable
class TvRemote {
    private val media = MutableSharedFlow<RemoteMediaKey>(extraBufferCapacity = 8)

    /** Media keys pressed while the app shows; the open player plays, pauses and seeks on them. */
    val mediaKeys: SharedFlow<RemoteMediaKey> = media.asSharedFlow()

    internal var onBack: (() -> Unit)? = null

    /** Asked first about each media key: true when it took the key, which the player then doesn't get. */
    internal var onMediaKey: ((RemoteMediaKey) -> Boolean)? = null

    /** The remote's Back: goes back one step in the app, and leaves it (through the scope's `onExit`) at its root. */
    fun back() {
        onBack?.invoke()
    }

    fun press(key: RemoteMediaKey) {
        if (onMediaKey?.invoke(key) != true) media.tryEmit(key)
    }
}
