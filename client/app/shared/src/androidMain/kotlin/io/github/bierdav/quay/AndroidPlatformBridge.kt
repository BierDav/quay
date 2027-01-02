package io.github.bierdav.quay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
    /**
     * Whether trailers play in Quay's own player: on a TV, where there is no YouTube app to hand them to. A phone
     * opens them as YouTube links instead, in whichever app handles youtube.com ([openExternalUrl]).
     */
    override val playsTrailers: Boolean = !supportsDownloads,
    /** Plays in the activity's own player instead of opening [PhonePlaybackActivity]: the TV's, which can dock. */
    private val playHere: ((PlaybackRequest) -> Unit)? = null,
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

    override fun play(request: PlaybackRequest) {
        playHere?.let { return it(request) }
        context.startActivity(
            PhonePlaybackActivity.intent(
                context = context,
                slot = PlaybackSlot(profileId, request.titleId, request.episodeId, request.videoId, request.trailer),
                title = request.title,
                episodeTitle = request.subtitle,
                startPositionSeconds = request.startPositionSeconds,
                startPaused = request.startPaused,
            ),
        )
    }

    /**
     * Opens [url] in the app that registered its domain, such as whichever YouTube app handles youtube.com, and in
     * the browser only when no app did.
     */
    override fun openExternalUrl(url: String) {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
        // Before Android 11 the system picks the link's app itself, the user's default for the domain first.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val app = Intent(view).addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
            if (runCatching { context.startActivity(app) }.isSuccess) return
        }
        runCatching { context.startActivity(view) }
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T =
        phoneAuth.withSignedInApi(profileId, block)
}
