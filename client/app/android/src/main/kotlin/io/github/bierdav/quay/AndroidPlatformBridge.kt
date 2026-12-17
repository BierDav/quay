package io.github.bierdav.quay

import android.content.Context
import android.content.Intent
import android.net.Uri
import quay.api.QuayApiClient
import quay.data.download.DownloadOrder
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge

/** Android implementation of the shared screens' platform contract: in-app player, notifications, app storage. */
internal class AndroidPlatformBridge(
    private val context: Context,
    private val phoneAuth: PhoneAuth,
    private val profileId: String,
    /** False on a TV, which streams only, so the shared screens hide every download control. */
    override val supportsDownloads: Boolean = true,
) : QuayPlatformBridge {
    override val downloads = PhoneDownloads.engine.downloads
    override val pauseOnMetered = PhoneDownloads.pauseOnMetered
    override val streamCacheBytes = PhoneDownloads.streamCacheBytes
    override val streamCacheUsedBytes = PhoneDownloads.streamCache.usedBytes

    override fun setPauseOnMetered(enabled: Boolean) = PhoneDownloads.setPauseOnMetered(enabled)
    override fun setStreamCacheBytes(bytes: Long) = PhoneDownloads.setStreamCacheBytes(bytes)
    override fun isSeriesTracked(titleId: String) = PhoneDownloads.isSeriesTracked(titleId)
    override fun setSeriesTracked(titleId: String, tracked: Boolean) = PhoneDownloads.setSeriesTracked(titleId, tracked)
    override fun downloadedSizeBytes(videoId: String) = PhoneDownloads.engine.sizeBytes(videoId)
    override suspend fun refreshDownloads() = PhoneDownloads.engine.refresh()
    override fun enqueueDownload(videoId: String, label: String, order: DownloadOrder) =
        PhoneDownloads.engine.enqueue(videoId, label, order)
    override fun removeDownload(videoId: String) = PhoneDownloads.engine.remove(videoId)
    override fun retryDownload(videoId: String, order: DownloadOrder) = PhoneDownloads.engine.retry(videoId, order)

    override val playsTrailers = true

    override fun play(request: PlaybackRequest) {
        context.startActivity(
            PhonePlaybackActivity.intent(
                context = context,
                slot = PlaybackSlot(profileId, request.titleId, request.episodeId, request.videoId, request.trailer),
                title = request.title,
                episodeTitle = request.subtitle,
            ),
        )
    }

    override fun openExternalUrl(url: String) {
        val uri = Uri.parse(url)
        val view = Intent(Intent.ACTION_VIEW, uri)
        // Prefer the YouTube app for trailers; fall back to whatever handles the link.
        if (uri.host?.endsWith("youtube.com") == true &&
            runCatching { context.startActivity(Intent(view).setPackage(YOUTUBE_PACKAGE)) }.isSuccess
        ) {
            return
        }
        runCatching { context.startActivity(view) }
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T =
        phoneAuth.withSignedInApi(profileId, block)

    private companion object {
        const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    }
}
