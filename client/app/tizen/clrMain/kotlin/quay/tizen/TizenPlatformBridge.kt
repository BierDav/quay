package quay.tizen

import System.Convert
import System.IO.Directory
import System.IO.File
import System.IO.Path
import System.Security.Cryptography.SHA256
import System.Text.Encoding
import System.Threading.Monitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import quay.api.QuayApiClient
import quay.api.generated.models.TitleDetailDTO
import quay.data.download.DownloadOrder
import quay.data.download.DownloadState
import quay.tizen.auth.TizenAuth
import quay.tizen.auth.replacePrivately
import quay.ui.shared.PlaybackRequest
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.restore.UiStateStorage
import quay.ui.shared.tv.TvPlayerDock

/** The TV's side of the shared screens, as WebPlatformBridge: streaming only, nothing is downloaded. */
internal class TizenPlatformBridge(
    private val auth: TizenAuth,
    val profile: String,
    private val openUrl: (String) -> Unit,
) : QuayPlatformBridge {
    override val downloads: StateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
    private val pauseOnMeteredState = MutableStateFlow(false)
    override val pauseOnMetered: StateFlow<Boolean> = pauseOnMeteredState.asStateFlow()
    override val supportsDownloads: Boolean get() = false

    override fun setPauseOnMetered(enabled: Boolean) {
        pauseOnMeteredState.value = enabled
    }

    override fun isSeriesTracked(titleId: String): Boolean = false
    override fun setSeriesTracked(titleId: String, tracked: Boolean) = Unit
    override fun downloadedSizeBytes(videoId: String): Long = 0L
    override fun enqueueDownload(videoId: String, label: String, order: DownloadOrder) = Unit
    override fun removeDownload(videoId: String) = Unit

    private val nowPlayingState = MutableStateFlow<PlaybackRequest?>(null)

    /** What the player shows over the app; null while it is closed. */
    val nowPlaying: StateFlow<PlaybackRequest?> = nowPlayingState.asStateFlow()
    val playerDock = TvPlayerDock(onStop = ::closePlayer)

    override fun play(request: PlaybackRequest) {
        nowPlayingState.value = request
        playerDock.show(request.title)
    }

    fun closePlayer() {
        nowPlayingState.value = null
        playerDock.ended()
    }

    override fun openExternalUrl(url: String) = openUrl(url)

    /** What the server knows of a title, for a TV that hasn't synced it. */
    suspend fun title(id: String): TitleDetailDTO = withApi { client ->
        val response = client.catalog.getTitle(id)
        check(response.success) { "No such title." }
        response.body()
    }

    override suspend fun <T> withApi(block: suspend (QuayApiClient) -> T): T = auth.withSignedInApi(profile, block)
}

/** Where each profile's app stood, one file each in the app's data folder. */
class FileUiStateStorage(dataDirectory: String) : UiStateStorage {
    private val folder = Path.Combine(dataDirectory, "ui")
    private val lock = Any()
    private val written = HashMap<String, Long>()

    override fun read(key: String): String? = file(key).let { if (File.Exists(it)) File.ReadAllText(it) else null }

    override fun write(key: String, value: String, sequence: Long) {
        Monitor.Enter(lock)
        try {
            val last = written[key]
            if (last != null && sequence <= last) return
            Directory.CreateDirectory(folder)
            replacePrivately(file(key), value)
            written[key] = sequence
        } finally {
            Monitor.Exit(lock)
        }
    }

    /** The app starts at Home again, for every profile: where one stood may be what made Quay fail. */
    fun forget() {
        Monitor.Enter(lock)
        try {
            if (Directory.Exists(folder)) Directory.Delete(folder, true)
        } finally {
            Monitor.Exit(lock)
        }
    }

    /** [key] has a server's address in it, which is no file name. */
    private fun file(key: String) =
        Path.Combine(folder, Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(key))) + ".json")
}
