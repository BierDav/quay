package quay.desktop.airplay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.time.Duration.Companion.seconds

/**
 * Answers the receiver's NTP-style timing requests on a UDP port of its own, as AirPlay 2 senders must once SETUP
 * names "NTP" as the timing protocol: each answer echoes the request's send time and gives this clock's time as both
 * receive and send time.
 */
internal class TimingResponder(scope: CoroutineScope, address: InetAddress) : Closeable {
    private val socket = DatagramSocket(InetSocketAddress(address, 0))

    /** The UDP port to give the receiver. */
    val port: Int = socket.localPort

    init {
        scope.launch {
            val buffer = ByteArray(PACKET_SIZE * 4)
            while (answerNext(buffer)) Unit
        }
    }

    /** Answers the next request; false once the socket is closed. */
    private fun answerNext(buffer: ByteArray): Boolean {
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.receive(packet)
            if (packet.length >= PACKET_SIZE) {
                val reply = answer(buffer.copyOf(packet.length))
                socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
            }
        } catch (_: IOException) {
            // Closed, or a send that failed; either way the loop asks the socket.
        }
        return !socket.isClosed
    }

    override fun close() {
        socket.close()
    }

    companion object {
        private const val PACKET_SIZE = 32
        private const val NTP_EPOCH_OFFSET = 0x83AA7E80L

        /** The answer to timing request [request] at [nowMillis] (ms since 1970). */
        fun answer(request: ByteArray, nowMillis: Long = System.currentTimeMillis()): ByteArray {
            val seconds = nowMillis / 1000 + NTP_EPOCH_OFFSET
            val fraction = ((nowMillis % 1000) shl 32) / 1000
            return ByteBuffer.allocate(PACKET_SIZE)
                .put(request[0])
                .put(0xD3.toByte())
                .putShort(7)
                .putInt(0)
                .put(request, 24, 8)
                .putInt(seconds.toInt()).putInt(fraction.toInt())
                .putInt(seconds.toInt()).putInt(fraction.toInt())
                .array()
        }
    }
}

/**
 * The event channel a receiver opens a port for in its SETUP answer. It has to be connected (encrypted with keys from
 * the session's secret) for playback to go ahead. The receiver's messages on it are acknowledged; the commands among
 * them (`POST /command`, as a TV that only speaks AirPlay video v2 reports playback) go to [onCommand], decoded.
 */
internal class EventChannel private constructor(
    private val socket: Socket,
    cipher: HapFrameCipher,
    private val onCommand: ((Map<String, Any?>) -> Unit)?,
) : Closeable {
    init {
        socket.soTimeout = 0
    }

    private val output = socket.getOutputStream()
    private val input = DecryptingInputStream(BufferedInputStream(socket.getInputStream()), cipher)
    private val frames = cipher

    private fun serve(scope: CoroutineScope) {
        scope.launch {
            while (acknowledgeNext()) Unit
        }
    }

    /** Reads the next request and answers 200; false once the connection is gone. */
    private fun acknowledgeNext(): Boolean = try {
        val request = AirPlayMessage.read(input)
        if (request.start.startsWith("POST /command ")) decodeCommand(request.body)?.let { onCommand?.invoke(it) }
        val protocol = request.start.substringAfterLast(' ').ifBlank { "RTSP/1.0" }
        val headers = buildList {
            add("Content-Length" to "0")
            add("Audio-Latency" to "0")
            request.header("Server")?.let { add("Server" to it) }
            request.header("CSeq")?.let { add("CSeq" to it) }
        }
        val text = StringBuilder("$protocol 200 OK\r\n")
        for ((name, value) in headers) text.append("$name: $value\r\n")
        text.append("\r\n")
        output.write(frames.encrypt(text.toString().toByteArray()))
        output.flush()
        true
    } catch (_: IOException) {
        false
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        private const val CONNECT_TRIES = 5

        /**
         * The command in a `POST /command` [body]: a binary property list whose `params.data` is the command, itself a
         * binary property list. Null when it is not one.
         */
        fun decodeCommand(body: ByteArray): Map<String, Any?>? = runCatching {
            val outer = BinaryPlist.decode(body) as? Map<*, *>
            val data = (outer?.get("params") as? Map<*, *>)?.get("data") as? ByteArray
            @Suppress("UNCHECKED_CAST")
            data?.let { BinaryPlist.decode(it) as? Map<String, Any?> }
        }.getOrNull()

        /**
         * Connects to the event [port] and keeps acknowledging what comes in on [scope], handing the commands among it
         * to [onCommand].
         */
        suspend fun connect(
            scope: CoroutineScope,
            host: InetAddress,
            port: Int,
            secret: ByteArray,
            onCommand: ((Map<String, Any?>) -> Unit)? = null,
        ): EventChannel {
            // The keys are named from the receiver's side: it writes with the "write" key, so this end reads with it.
            val cipher = HapFrameCipher(
                writeKey = HapCrypto.hkdf("Events-Salt", "Events-Read-Encryption-Key", secret),
                readKey = HapCrypto.hkdf("Events-Salt", "Events-Write-Encryption-Key", secret),
            )
            var tries = 0
            while (true) {
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(host, port), AirPlayConnection.TIMEOUT.inWholeMilliseconds.toInt())
                    return EventChannel(socket, cipher, onCommand).also { it.serve(scope) }
                } catch (e: IOException) {
                    runCatching { socket.close() }
                    // Some receivers open the port a little after answering SETUP.
                    if (e !is ConnectException || ++tries >= CONNECT_TRIES) throw e
                    delay(1.seconds)
                }
            }
        }
    }
}
