package io.github.bierdav.quay

import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.util.ReleasableExecutor
import androidx.media3.extractor.text.SubtitleParser
import com.google.common.base.Supplier

/**
 * Plays what [DefaultMediaSourceFactory] plays, except a package the server still makes ([MediaItem]s with
 * [LivePackagePlayer.LIVE_CONFIGURATION]). Its playlists grow only as fast as the upload behind them arrives, so they
 * may not change for minutes; ExoPlayer would give such a playlist up as stuck after three and a half segments and
 * stop playback. This one waits on it as long as the server waits on the upload, buffering meanwhile.
 */
@UnstableApi
internal class LivePackageMediaSourceFactory(dataSourceFactory: DataSource.Factory) : MediaSource.Factory {
    private val default = DefaultMediaSourceFactory(dataSourceFactory)
    private val growing = HlsMediaSource.Factory(dataSourceFactory).setPlaylistTrackerFactory(PATIENT_TRACKER)
    private val factories = listOf(default, growing)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        if (mediaItem.liveConfiguration == LivePackagePlayer.LIVE_CONFIGURATION) {
            growing.createMediaSource(mediaItem)
        } else {
            default.createMediaSource(mediaItem)
        }

    override fun getSupportedTypes(): IntArray = default.supportedTypes

    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = apply {
        factories.forEach { it.setDrmSessionManagerProvider(provider) }
    }

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = apply {
        factories.forEach { it.setLoadErrorHandlingPolicy(policy) }
    }

    override fun setCmcdConfigurationFactory(factory: CmcdConfiguration.Factory) = apply {
        factories.forEach { it.setCmcdConfigurationFactory(factory) }
    }

    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory) = apply {
        factories.forEach { it.setSubtitleParserFactory(factory) }
    }

    override fun setDownloadExecutor(executor: Supplier<ReleasableExecutor>) = apply {
        factories.forEach { it.setDownloadExecutor(executor) }
    }

    private companion object {
        /**
         * How many target durations a growing playlist may stay unchanged before it counts as stuck: with six-second
         * segments, ten minutes, as long as the server waits on an upload before it gives up packaging it early.
         */
        const val STUCK_TARGET_DURATIONS = 100.0

        val PATIENT_TRACKER = HlsPlaylistTracker.Factory { dataSource, policy, parser, cmcd, executor ->
            DefaultHlsPlaylistTracker(dataSource, policy, parser, cmcd, STUCK_TARGET_DURATIONS, executor)
        }
    }
}
