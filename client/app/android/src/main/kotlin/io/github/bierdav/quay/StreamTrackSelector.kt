package io.github.bierdav.quay

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList
import quay.data.model.Resolution

@UnstableApi
internal class StreamTrackSelector(context: Context, val video: StreamVideo = StreamVideo()) :
    DefaultTrackSelector(context, video)

/** Keep the same adaptive selection throughout recovery. Changing overrides flushes Media3’s HLS sample queues. */
@UnstableApi
internal class StreamVideo(private val clock: Clock = Clock.DEFAULT) : AdaptiveTrackSelection.Factory() {
    /** The next picture Media3 asks for, read by the cache on the application thread. */
    @Volatile var prefetch: Resolution? = null
        private set

    // A track change replaces the selection, but not the stream it was recovering.
    private var recoverUntilMs = C.TIME_UNSET

    override fun createAdaptiveTrackSelection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        bandwidthMeter: BandwidthMeter,
        adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>,
    ): AdaptiveTrackSelection {
        if (group.type != C.TRACK_TYPE_VIDEO) {
            return super.createAdaptiveTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints)
        }
        return object : AdaptiveTrackSelection(
            group,
            tracks,
            type,
            bandwidthMeter,
            DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
            DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
            DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
            DEFAULT_MAX_WIDTH_TO_DISCARD,
            DEFAULT_MAX_HEIGHT_TO_DISCARD,
            DEFAULT_BANDWIDTH_FRACTION,
            DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
            adaptationCheckpoints,
            clock,
        ) {
            private var enabledAtMs = 0L
            private var speed = 1f
            private var live = false

            override fun enable() {
                super.enable()
                enabledAtMs = clock.elapsedRealtime()
            }

            override fun disable() {
                super.disable()
                prefetch = null
            }

            override fun onPlaybackSpeed(playbackSpeed: Float) {
                super.onPlaybackSpeed(playbackSpeed)
                speed = playbackSpeed
            }

            // Media3 skips startup and seeks but can report buffering as it enables a new track.
            override fun onRebuffer() {
                val now = clock.elapsedRealtime()
                if (!live && now - enabledAtMs >= 1_000) recoverUntilMs = now + RECOVERY_MS
            }

            override fun updateSelectedTrack(
                playbackPositionUs: Long,
                bufferedDurationUs: Long,
                availableDurationUs: Long,
                queue: List<MediaChunk>,
                mediaChunkIterators: Array<MediaChunkIterator>,
            ) {
                live = availableDurationUs != C.TIME_UNSET
                val bufferedMs = bufferedDurationUs / 1_000 / speed
                if (clock.elapsedRealtime() >= recoverUntilMs && bufferedMs >= RECOVERY_MS) {
                    recoverUntilMs = C.TIME_UNSET
                }
                super.updateSelectedTrack(
                    playbackPositionUs,
                    bufferedDurationUs,
                    availableDurationUs,
                    queue,
                    mediaChunkIterators,
                )
                prefetch = selectedFormat.run { Resolution.of(width, height) }
            }

            // Media3 falls back to the lowest non-excluded format if none fits the estimate.
            override fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long) =
                recoverUntilMs == C.TIME_UNSET && super.canSelectFormat(format, trackBitrate, effectiveBitrate)

            override fun shouldCancelChunkLoad(
                playbackPositionUs: Long,
                loadingChunk: Chunk,
                queue: List<MediaChunk>,
            ): Boolean {
                // With more buffered, Media3 defers the switch down and would load the cancelled segment again.
                val maxAheadUs = DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS * 1_000L
                return recoverUntilMs != C.TIME_UNSET && selectedIndex != length - 1 &&
                    loadingChunk.startTimeUs - playbackPositionUs < maxAheadUs &&
                    !isTrackExcluded(length - 1, clock.elapsedRealtime())
            }
        }
    }
}

private const val RECOVERY_MS = 20_000L
