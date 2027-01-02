package io.github.bierdav.quay

import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi

/**
 * [player] for a video whose package the server still makes: its HLS playlists are EVENT playlists that grow
 * until they end, which ExoPlayer plays as a live stream whose duration is what exists so far. While it does, this
 * reports the whole video's duration ([fullDurationMs], from the server's probe), so the seek bar is the video's,
 * and keeps every seek within what exists, a few seconds before its end. Once the playlists end, the video is a
 * plain one and this passes everything through.
 */
@UnstableApi
internal class LivePackagePlayer(player: Player) : ForwardingPlayer(player) {
    /** The whole video's duration while its package is still being made; null for any other video. */
    @Volatile var fullDurationMs: Long? = null

    /** What exists of the video, while it grows; null once it is whole (or for any other video), and until known. */
    val availableMs: Long?
        get() {
            if (fullDurationMs == null || !wrappedPlayer.isCurrentMediaItemDynamic) return null
            return wrappedPlayer.duration.takeIf { it != C.TIME_UNSET }
        }

    /** Whether it plays at the end of what exists of a video still being made. */
    val atLiveEdge: Boolean get() = availableMs?.let { currentPosition >= it - LIVE_EDGE_MS } == true

    override fun getDuration(): Long {
        val full = fullDurationMs
        val available = availableMs ?: return super.getDuration()
        return maxOf(full ?: 0L, available)
    }

    override fun getContentDuration(): Long = if (availableMs != null) duration else super.getContentDuration()

    /** A video still being made plays from where it is, as any other video does; it is not live television. */
    override fun isCurrentMediaItemLive(): Boolean = availableMs == null && super.isCurrentMediaItemLive()

    override fun seekTo(positionMs: Long) = super.seekTo(withinAvailable(positionMs))

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) =
        super.seekTo(mediaItemIndex, withinAvailable(positionMs))

    override fun seekForward() {
        if (availableMs == null) super.seekForward() else seekTo(currentPosition + seekForwardIncrement)
    }

    override fun seekBack() {
        if (availableMs == null) super.seekBack() else seekTo((currentPosition - seekBackIncrement).coerceAtLeast(0))
    }

    /** [positionMs] within what exists of a video still being made, a little before its end; where a seek lands. */
    fun withinAvailable(positionMs: Long): Long {
        val available = availableMs ?: return positionMs
        return positionMs.coerceAtMost((available - LIVE_EDGE_MS).coerceAtLeast(0))
    }

    /** Resolves a growing package's start when its first real timeline arrives, even if it has already finished. */
    fun restorePositionMs(positionMs: Long): Long? {
        val timeline = currentTimeline
        if (timeline.isEmpty) return null
        val window = timeline.getWindow(currentMediaItemIndex, Timeline.Window())
        if (window.isPlaceholder || window.durationMs == C.TIME_UNSET) return null
        return withinAvailable(positionMs).coerceAtMost(window.durationMs)
    }

    companion object {
        /** How far before the end of what exists a seek past it lands, so playback does not stall at once. */
        const val LIVE_EDGE_MS = 3_000L

        /**
         * Where to ask ExoPlayer to start [item] so it starts at [positionMs]. ExoPlayer takes a start of 0 for its
         * default position, which for a growing package is near the end of what exists, as for live television; a
         * millisecond in, it starts where asked.
         */
        fun startPositionMs(item: MediaItem, positionMs: Long): Long =
            if (item.liveConfiguration == LIVE_CONFIGURATION) positionMs.coerceAtLeast(1) else positionMs

        /**
         * How a growing package plays: at normal speed throughout. ExoPlayer would otherwise speed up or slow down
         * to keep a live stream a set distance behind its end.
         */
        val LIVE_CONFIGURATION: MediaItem.LiveConfiguration = MediaItem.LiveConfiguration.Builder()
            .setMinPlaybackSpeed(1f)
            .setMaxPlaybackSpeed(1f)
            .build()
    }
}
