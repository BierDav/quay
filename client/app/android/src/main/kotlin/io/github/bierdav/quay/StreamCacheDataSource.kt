package io.github.bierdav.quay

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.runBlocking
import quay.data.download.StreamCache
import quay.data.download.StreamSession
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import kotlin.coroutines.cancellation.CancellationException

/**
 * Reads what ExoPlayer streams from the server through [PhoneDownloads.streamCache] while a [PhonePlayback] has a
 * session open for it; anything else (downloads, trailers) goes to [upstream] as before.
 */
@UnstableApi
internal class StreamCacheDataSource(
    private val upstream: DataSource,
    /** The cache whose sessions it reads through; the app's [PhoneDownloads.streamCache] unless a test passes one. */
    private val streamCache: () -> StreamCache = { PhoneDownloads.streamCache },
) : DataSource {
    private var direct: DataSource? = null
    private var file: RandomAccessFile? = null
    private var uri: Uri? = null
    private var remaining = 0L

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        val session = streamCache().sessionFor(url)
        val name = session?.nameOf(url)
        if (session == null || name == null) {
            direct = upstream
            return upstream.open(dataSpec)
        }
        val opened = RandomAccessFile(cachedFile(session, name), "r")
        val length = opened.length()
        if (dataSpec.position > length) {
            opened.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        opened.seek(dataSpec.position)
        val available = length - dataSpec.position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(dataSpec.length, available)
        file = opened
        uri = dataSpec.uri
        return remaining
    }

    /** The file of [name], waiting while the cache fetches it; any failure is a load ExoPlayer retries. */
    @Suppress("TooGenericExceptionCaught")
    private fun cachedFile(session: StreamSession, name: String): File = try {
        File(runBlocking { session.file(name) }.toString())
    } catch (stopped: InterruptedException) {
        throw InterruptedIOException().apply { initCause(stopped) }
    } catch (failure: Exception) {
        throw when (failure) {
            is CancellationException -> InterruptedIOException().apply { initCause(failure) }
            is IOException -> failure
            else -> IOException(failure)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        direct?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        val read = if (remaining ==
            0L
        ) {
            -1
        } else {
            checkNotNull(file).read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        }
        if (read < 0) return C.RESULT_END_OF_INPUT
        remaining -= read
        return read
    }

    override fun getUri(): Uri? = direct?.uri ?: uri

    override fun getResponseHeaders(): Map<String, List<String>> = direct?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            direct?.close()
            file?.close()
        } finally {
            direct = null
            file = null
            uri = null
            remaining = 0L
        }
    }

    class Factory(
        private val upstream: DataSource.Factory,
        private val streamCache: () -> StreamCache = { PhoneDownloads.streamCache },
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = StreamCacheDataSource(upstream.createDataSource(), streamCache)
    }
}
