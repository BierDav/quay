package quay.desktop.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import quay.desktop.MacNative
import quay.ui.player.PlayerSession
import kotlin.math.abs

private const val SKIP_MS = 10_000L

/**
 * Publishes the session to macOS Now Playing (Control Center, the menu bar, the lock screen) and
 * takes the media keys, AirPods and Control Center buttons while the player is open.
 */
@Composable
internal fun NowPlayingEffect(playback: PlayerSession) {
    if (!MacNative.loaded) return
    val commands = remember(playback) { Channel<RemoteCommand>(Channel.UNLIMITED) }
    DisposableEffect(playback) {
        // Called on the AppKit thread; the player is driven from composition's.
        MacNowPlaying.start { command, value -> commands.trySend(RemoteCommand(command, value)) }
        onDispose {
            commands.close()
            MacNowPlaying.stop()
        }
    }
    LaunchedEffect(playback) {
        for (command in commands) playback.perform(command)
    }
    LaunchedEffect(playback) {
        val artwork = playback.artworkUrl()
        var published: Published? = null
        // macOS advances the clock itself from the rate, so only a pause, a new duration or a jump (a
        // seek) needs publishing; checked once per second of playback. A stall for media publishes as paused
        // (the shared status does not count loading as playing), so the clock waits with the picture.
        snapshotFlow {
            val status = playback.status
            NowPlayingSnapshot(status.playing, status.durationMs, status.positionMs / 1_000)
        }
            .distinctUntilChanged()
            .collect { snapshot ->
                val position = playback.status.positionMs
                val now = System.nanoTime()
                val last = published
                val unchanged = last != null && last.playing == snapshot.playing &&
                    last.durationMs == snapshot.durationMs && abs(position - last.expectedAt(now)) < DRIFT_MS
                if (unchanged) return@collect
                val episode = playback.episode
                MacNowPlaying.update(
                    title = episode ?: playback.title,
                    artist = playback.title.takeIf { episode != null },
                    artwork = artwork,
                    duration = snapshot.durationMs / 1_000.0,
                    elapsed = position / 1_000.0,
                    playing = snapshot.playing,
                )
                published = Published(snapshot.playing, snapshot.durationMs, position, now)
            }
    }
}

private const val DRIFT_MS = 1_500L

private data class NowPlayingSnapshot(val playing: Boolean, val durationMs: Long, val second: Long)

/** What macOS was last told; while playing it extrapolates the position from it. */
private class Published(val playing: Boolean, val durationMs: Long, val positionMs: Long, val atNanos: Long) {
    fun expectedAt(nanos: Long): Long = if (playing) positionMs + (nanos - atNanos) / 1_000_000 else positionMs
}

private class RemoteCommand(val code: Int, val value: Double)

private fun PlayerSession.perform(command: RemoteCommand) {
    when (command.code) {
        MacNowPlaying.PLAY -> play()
        MacNowPlaying.PAUSE -> pause()
        MacNowPlaying.TOGGLE -> if (status.showsPause) pause() else play()
        MacNowPlaying.SKIP_FORWARD -> seekBy(SKIP_MS)
        MacNowPlaying.SKIP_BACKWARD -> seekBy(-SKIP_MS)
        MacNowPlaying.SEEK -> seekTo((command.value * 1_000).toLong())
    }
}

/** JNI half of `src/main/macos/NowPlaying.m`. */
internal object MacNowPlaying {
    const val PLAY = 0
    const val PAUSE = 1
    const val TOGGLE = 2
    const val SKIP_FORWARD = 3
    const val SKIP_BACKWARD = 4
    const val SEEK = 5

    fun interface Listener {
        fun onCommand(command: Int, value: Double)
    }

    external fun start(listener: Listener)

    @Suppress("LongParameterList")
    external fun update(
        title: String,
        artist: String?,
        artwork: String?,
        duration: Double,
        elapsed: Double,
        playing: Boolean,
    )

    external fun stop()
}
