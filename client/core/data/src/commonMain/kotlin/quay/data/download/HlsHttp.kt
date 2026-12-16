package quay.data.download

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readAvailable
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

private const val COPY_BUFFER = 64 * 1024

/** A client for [HlsHttp]: it gives up on a server that does not answer, but not on a long download. */
fun hlsHttpClient(): HttpClient = HttpClient {
    expectSuccess = false
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 30_000
    }
}

/** Fetches the playlists and files of an HLS package. */
class HlsHttp(private val client: HttpClient = hlsHttpClient()) {
    suspend fun text(url: String): String = client.prepareGet(url).execute { response ->
        if (response.status.value !in 200..299) throw DownloadHttpException(response.status.value)
        response.bodyAsText()
    }

    /** Saves [url] to [dest], replacing it, and reports each chunk's size to [onBytes] as it arrives. */
    suspend fun file(url: String, dest: Path, onBytes: suspend (Int) -> Unit = {}) {
        client.prepareGet(url).execute { response ->
            if (response.status.value !in 200..299) throw DownloadHttpException(response.status.value)
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(COPY_BUFFER)
            SystemFileSystem.sink(dest).buffered().use { sink ->
                while (true) {
                    val read = channel.readAvailable(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        sink.write(buffer, 0, read)
                        onBytes(read)
                    }
                }
            }
        }
    }
}

/** Whether another try of a failed request may work: a broken connection, or a busy or failing server. */
fun isTransientDownloadFailure(failure: Throwable): Boolean =
    failure is IOException || (failure as? DownloadHttpException)?.transient == true ||
        failure::class.simpleName.orEmpty().contains("Timeout")

private val offlineFailures = setOf("UnknownHostException", "ConnectException", "NoRouteToHostException")

/** The reason a download stopped, as the Downloads page shows it. */
fun downloadFailureMessage(failure: Throwable): String {
    val kind = failure::class.simpleName.orEmpty()
    return when {
        failure is DownloadHttpException -> when (failure.status) {
            401, 403 -> "Not allowed to download this video"
            404 -> "This video is no longer on the server"
            else -> "The server answered HTTP ${failure.status}"
        }

        kind in offlineFailures -> "No connection to the server"

        kind.contains("Timeout") -> "The server stopped answering"

        failure is IOException -> failure.message?.takeIf { it.isNotBlank() } ?: "The connection broke off"

        else -> failure.message?.takeIf { it.isNotBlank() } ?: "Download failed"
    }
}

internal fun Path.exists(): Boolean = SystemFileSystem.exists(this)

internal fun Path.sizeOrZero(): Long = SystemFileSystem.metadataOrNull(this)?.size?.coerceAtLeast(0) ?: 0L

internal fun Path.isDirectory(): Boolean = SystemFileSystem.metadataOrNull(this)?.isDirectory == true

internal fun Path.children(): List<Path> = if (isDirectory()) SystemFileSystem.list(this).toList() else emptyList()

internal fun Path.readTextOrNull(): String? = if (exists()) {
    SystemFileSystem.source(this).buffered().use { it.readByteArray().decodeToString() }
} else {
    null
}

internal fun Path.writeText(text: String) {
    SystemFileSystem.sink(this).buffered().use { it.write(text.encodeToByteArray()) }
}

/** Writes through a temporary file, so a reader never sees half of [text]. */
internal fun Path.writeTextAtomically(text: String) {
    val part = Path(parent!!, "$name.part")
    part.writeText(text)
    SystemFileSystem.atomicMove(part, this)
}

internal fun Path.deleteRecursively() {
    if (!exists()) return
    if (isDirectory()) children().forEach { it.deleteRecursively() }
    SystemFileSystem.delete(this, mustExist = false)
}

internal fun Path.sizeRecursively(): Long = if (isDirectory()) {
    children().sumOf {
        it.sizeRecursively()
    }
} else {
    sizeOrZero()
}
