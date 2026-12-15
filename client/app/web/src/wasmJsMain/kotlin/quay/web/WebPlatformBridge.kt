package quay.web

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import quay.api.QuayApiClient
import quay.data.model.EpisodeId
import quay.data.model.TitleId
import quay.data.repository.OfflineFirstProgressRepository
import quay.data.sync.ProfileSyncStore
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import kotlin.time.Clock

private const val WATCHED_FRACTION = 0.9

/** The browser's side of the shared screens: streaming in an HTML `<video>`, no offline downloads. */
internal class WebPlatformBridge(
    private val auth: WebAuth,
    private val store: ProfileSyncStore,
    private val scope: CoroutineScope,
    private val onError: suspend (String) -> Unit,
) : QuayPlatformBridge {
    override val downloadProgress: StateFlow<Map<String, Float>> = MutableStateFlow(emptyMap())
    override val downloadSpeedBytesPerSec: StateFlow<Map<String, Long>> = MutableStateFlow(emptyMap())
    private val pauseOnMeteredState = MutableStateFlow(false)
    override val pauseOnMetered: StateFlow<Boolean> = pauseOnMeteredState.asStateFlow()
    override val supportsDownloads: Boolean get() = false

    // Saves run one at a time: the browser's SQLDelight driver has a single transaction slot, so a pause-time save
    // overlapping the periodic one would otherwise look like a nested transaction.
    private val progressWrites = Mutex()

    override fun setPauseOnMetered(enabled: Boolean) {
        pauseOnMeteredState.value = enabled
    }

    override fun isSeriesTracked(titleId: String): Boolean = false
    override fun setSeriesTracked(titleId: String, tracked: Boolean) = Unit
    override fun listDownloadedVideoIds(): List<String> = emptyList()
    override fun downloadedSizeBytes(videoId: String): Long = 0L
    override fun refreshCompletedDownloads(videoIds: List<String>) = Unit
    override fun enqueueDownload(videoId: String, label: String) = Unit
    override fun removeDownload(videoId: String) = Unit

    override fun play(request: PlaybackRequest) {
        scope.launch {
            val playback = try {
                auth.startPlayback(request.videoId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") err: Exception,
            ) {
                onError(err.message ?: "Could not start playback.")
                return@launch
            }
            val save: (Double, Double) -> Unit = { position, duration -> saveProgress(request, position, duration) }
            openVideoOverlay(
                url = playback.streamUrl,
                title = listOfNotNull(request.title, request.subtitle).joinToString(" — "),
                startSeconds = playback.positionSeconds,
                onProgress = save,
                onClose = save,
            )
        }
    }

    private fun saveProgress(request: PlaybackRequest, position: Double, duration: Double) {
        if (duration <= 0.0 || position < 0.0) return
        scope.launch {
            progressWrites.withLock {
                runCatching {
                    OfflineFirstProgressRepository(store.session.database).saveProgress(
                        profileId = store.profileId,
                        titleId = TitleId(request.titleId),
                        episodeId = request.episodeId?.let(::EpisodeId),
                        positionSeconds = position,
                        durationSeconds = duration,
                        watched = position / duration >= WATCHED_FRACTION,
                        now = Clock.System.now(),
                    )
                }
            }
        }
    }

    override fun openExternalUrl(url: String) = openInNewTab(url)

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(block)
}
