package quay.desktop.airplay

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.TreeMap
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One HTTP or RTSP message: a request (`start` is "METHOD uri PROTOCOL") or a response ("PROTOCOL code reason"). */
internal class AirPlayMessage(val start: String, val headers: Map<String, String>, val body: ByteArray) {
    /** A response's status code, or -1 for a request. */
    val status: Int get() = start.split(' ').getOrNull(1)?.toIntOrNull() ?: -1

    /** The header [name], however the peer capitalised it. */
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    /** The body as a binary property list's top dictionary, or null when there is none. */
    fun plist(): Map<String, Any?>? = if (BinaryPlist.isBinaryPlist(body)) {
        @Suppress("UNCHECKED_CAST")
        BinaryPlist.decode(body) as? Map<String, Any?>
    } else {
        null
    }

    override fun toString(): String = "$start (${body.size} bytes)"

    companion object {
        /** Reads one message from [input]: start line, headers, then a body of Content-Length (or chunked). */
        fun read(input: InputStream): AirPlayMessage {
            var start = nextLine(input)
            while (start.isEmpty()) start = nextLine(input)
            val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
            while (true) {
                val line = nextLine(input)
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
            }
            val body = when {
                headers["Transfer-Encoding"].equals("chunked", ignoreCase = true) -> readChunked(input)
                else -> readExactly(input, headers["Content-Length"]?.toIntOrNull() ?: 0)
            }
            return AirPlayMessage(start, headers, body)
        }

        private fun nextLine(input: InputStream): String = readLine(input) ?: throw EOFException("Connection closed")

        private fun readChunked(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val size = readLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16)
                    ?: throw IOException("Bad chunk header")
                if (size == 0) {
                    while (readLine(input)?.isNotEmpty() == true) Unit
                    return out.toByteArray()
                }
                out.write(readExactly(input, size))
                readLine(input)
            }
        }

        private fun readExactly(input: InputStream, size: Int): ByteArray {
            val bytes = input.readNBytes(size)
            if (bytes.size < size) throw EOFException("Connection closed inside a body")
            return bytes
        }

        private fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.UTF_8)
                if (b == '\n'.code) break
                if (out.size() > MAX_LINE) throw IOException("Header line too long")
                out.write(b)
            }
            return out.toString(Charsets.UTF_8).removeSuffix("\r")
        }

        /** Formats a message with these headers; Content-Length is added for a body. */
        fun format(start: String, headers: List<Pair<String, String>>, body: ByteArray): ByteArray {
            val text = StringBuilder(start).append("\r\n")
            for ((name, value) in headers) text.append(name).append(": ").append(value).append("\r\n")
            if (body.isNotEmpty() || start.startsWith("POST") || start.startsWith("PUT")) {
                text.append("Content-Length: ").append(body.size).append("\r\n")
            }
            text.append("\r\n")
            return text.toString().toByteArray(Charsets.UTF_8) + body
        }

        private const val MAX_LINE = 16 * 1024
    }
}

/**
 * The control connection to a receiver (its AirPlay port): HTTP/1.1 and RTSP/1.0 requests one at a time on one TCP
 * connection, plain until [enableEncryption] and HAP-framed after. Blocking; callers serialise and move it off the
 * main thread.
 */
internal class AirPlayConnection private constructor(private val socket: Socket) : Closeable {
    private val rawInput = BufferedInputStream(socket.getInputStream())
    private val rawOutput: OutputStream = socket.getOutputStream()
    private var input: InputStream = rawInput
    private var cipher: HapFrameCipher? = null
    private var cseq = 0

    /** The receiver's address. */
    val remoteAddress: InetAddress get() = socket.inetAddress

    /** This end's address, which the receiver can reach back to. */
    val localAddress: InetAddress get() = socket.localAddress

    /** The RTSP session's random ids, as AirPlay senders pick them once per connection. */
    val sessionId: Long = Random.nextLong(1L shl 32)
    private val dacpId = "%016X".format(Random.nextLong())
    private val activeRemote = Random.nextLong(1L shl 32).toString()

    /** Whether frames are encrypted now. */
    val encrypted: Boolean get() = cipher != null

    /** The URI RTSP requests on the session itself use. */
    val rtspUri: String get() = "rtsp://${localAddress.hostAddress}/$sessionId"

    /** From now on, frames go out sealed with [writeKey] and come in sealed with [readKey]. */
    fun enableEncryption(writeKey: ByteArray, readKey: ByteArray) {
        val frames = HapFrameCipher(writeKey, readKey)
        cipher = frames
        input = DecryptingInputStream(rawInput, frames)
    }

    /** Sends an HTTP/1.1 request and reads its response. */
    fun http(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: List<Pair<String, String>> = emptyList(),
    ): AirPlayMessage = exchange("$method $path HTTP/1.1", headers.withUserAgent(), body)

    /** Sends an RTSP/1.0 request (with CSeq and the DACP ids senders add) and reads its response. */
    fun rtsp(
        method: String,
        uri: String = rtspUri,
        body: ByteArray = ByteArray(0),
        headers: List<Pair<String, String>> = emptyList(),
    ): AirPlayMessage {
        val sequence = cseq++
        val all = listOf(
            "CSeq" to sequence.toString(),
            "DACP-ID" to dacpId,
            "Active-Remote" to activeRemote,
            "Client-Instance" to dacpId,
        ) + headers.withUserAgent()
        send("$method $uri RTSP/1.0", all, body)
        while (true) {
            // A late answer to an earlier request that timed out comes first; skip it.
            val response = AirPlayMessage.read(input)
            val answered = response.header("CSeq")?.trim()?.toIntOrNull()
            if (answered == null || answered >= sequence) return response
        }
    }

    private fun List<Pair<String, String>>.withUserAgent(): List<Pair<String, String>> {
        val hasOne = any { it.first.equals("User-Agent", ignoreCase = true) }
        return if (hasOne) this else listOf("User-Agent" to USER_AGENT) + this
    }

    private fun exchange(start: String, headers: List<Pair<String, String>>, body: ByteArray): AirPlayMessage {
        send(start, headers, body)
        return AirPlayMessage.read(input)
    }

    private fun send(start: String, headers: List<Pair<String, String>>, body: ByteArray) {
        val bytes = AirPlayMessage.format(start, headers, body)
        rawOutput.write(cipher?.encrypt(bytes) ?: bytes)
        rawOutput.flush()
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        /** AirPlay senders' user agent; receivers adapt to the version in it. */
        const val USER_AGENT = "AirPlay/550.10"

        /** How long connecting and each read may take. */
        val TIMEOUT: Duration = 10.seconds

        /** Connects to [host]:[port]. */
        fun connect(host: String, port: Int, timeout: Duration = TIMEOUT): AirPlayConnection {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), timeout.inWholeMilliseconds.toInt())
                socket.soTimeout = timeout.inWholeMilliseconds.toInt()
                socket.tcpNoDelay = true
                socket.keepAlive = true
            } catch (e: IOException) {
                runCatching { socket.close() }
                throw e
            }
            return AirPlayConnection(socket)
        }
    }
}
