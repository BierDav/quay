package io.github.bierdav.quay

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import quay.api.QuayApiClient
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge

/** Android implementation of the shared screens' platform contract: in-app player, notifications, app storage. */
internal class AndroidPlatformBridge(
    private val context: Context,
    private val phoneAuth: PhoneAuth,
    private val profileId: String,
    private val downloadScope: CoroutineScope,
    /** False on a TV, which streams only, so the shared screens hide every download control. */
    override val supportsDownloads: Boolean = true,
) : QuayPlatformBridge {
    override val downloadProgress = PhoneDownloads.progress
    override val downloadSpeedBytesPerSec = PhoneDownloads.speedBytesPerSec
    override val downloadErrors = PhoneDownloads.errors
    override val pauseOnMetered = PhoneDownloads.pauseOnMetered

    override fun setPauseOnMetered(enabled: Boolean) = PhoneDownloads.setPauseOnMetered(enabled)
    override fun isSeriesTracked(titleId: String) = PhoneDownloads.isSeriesTracked(titleId)
    override fun setSeriesTracked(titleId: String, tracked: Boolean) = PhoneDownloads.setSeriesTracked(titleId, tracked)
    override fun listDownloadedVideoIds() = PhoneDownloads.listDownloadedVideoIds(context)
    override fun downloadedSizeBytes(videoId: String) = PhoneDownloads.downloadedSizeBytes(context, videoId)
    override fun refreshCompletedDownloads(videoIds: List<String>) {
        PhoneDownloads.refreshCompleted(context, videoIds)
        PhoneDownloads.refreshInterrupted(context)
    }

    override fun enqueueDownload(videoId: String, label: String) =
        PhoneDownloads.enqueue(context, phoneAuth, downloadScope, videoId, label)

    override fun removeDownload(videoId: String) = PhoneDownloads.remove(context, videoId)
    override fun retryDownload(videoId: String) = PhoneDownloads.retry(context, phoneAuth, downloadScope, videoId)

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

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = phoneAuth.withSignedInApi(block)

    private companion object {
        const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    }
}
