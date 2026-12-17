package quay.desktop.airplay

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Finds AirPlay receivers with multicast DNS. */
object AirPlayDiscovery {
    private const val SERVICE = "_airplay._tcp.local"
    private const val MDNS_PORT = 5353
    private val MDNS_GROUP: InetAddress = InetAddress.getByName("224.0.0.251")

    /**
     * One mDNS round: every _airplay._tcp receiver answering within [window], this Mac included. The query goes out
     * from an ephemeral port, so responders answer it as a "legacy unicast" query, straight back to that port with
     * PTR, SRV, TXT and A records in one packet; nothing needs port 5353.
     */
    suspend fun browse(window: Duration = 2.seconds): List<AirPlayReceiver> = withContext(Dispatchers.IO) {
        val records = DnsRecords()
        DatagramSocket(InetSocketAddress(0)).use { socket ->
            val query = query()
            socket.send(DatagramPacket(query, query.size, MDNS_GROUP, MDNS_PORT))
            val deadline = System.nanoTime() + window.inWholeNanoseconds
            val buffer = ByteArray(9000)
            while (true) {
                val packet = receive(socket, buffer, deadline) ?: break
                try {
                    records.add(buffer.copyOf(packet.length), packet.address)
                } catch (_: IllegalArgumentException) {
                    // Not a DNS packet we can read; others may still be.
                }
            }
        }
        records.receivers()
    }

    /** The next packet before [deadline] (a [System.nanoTime]), or null once it passed. */
    private fun receive(socket: DatagramSocket, buffer: ByteArray, deadline: Long): DatagramPacket? {
        val left = (deadline - System.nanoTime()) / 1_000_000
        if (left <= 0) return null
        socket.soTimeout = left.toInt().coerceAtLeast(1)
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            socket.receive(packet)
            packet
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    /** One query for the PTR records of [SERVICE]. */
    internal fun query(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in SERVICE.split('.')) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(byteArrayOf(0, 0, TYPE_PTR.toByte(), 0, 1))
        return out.toByteArray()
    }

    /** Records gathered from answers, merged into receivers by [receivers]. */
    internal class DnsRecords {
        private val instances = LinkedHashSet<String>()
        private val services = HashMap<String, Pair<String, Int>>()
        private val texts = HashMap<String, Map<String, String>>()
        private val addresses = HashMap<String, LinkedHashSet<String>>()
        private val senders = HashMap<String, String>()

        /** Adds every record in [packet], an mDNS answer that came from [from]. */
        fun add(packet: ByteArray, from: InetAddress?) {
            val reader = DnsReader(packet)
            val header = reader.header()
            repeat(header.questions) { reader.skipQuestion() }
            repeat(header.records) {
                val record = reader.record()
                when (record.type) {
                    TYPE_PTR -> if (record.name.equals(SERVICE, ignoreCase = true)) {
                        val instance = reader.name(record.dataOffset)
                        instances.add(instance)
                        if (from is Inet4Address) senders[instance] = from.hostAddress
                    }

                    TYPE_SRV -> services[record.name] =
                        reader.name(record.dataOffset + 6) to reader.u16(record.dataOffset + 4)

                    TYPE_TXT -> texts[record.name] = reader.texts(record.dataOffset, record.dataLength)

                    TYPE_A -> if (record.dataLength == 4) {
                        val address = InetAddress.getByAddress(reader.bytes(record.dataOffset, 4)).hostAddress
                        addresses.getOrPut(record.name) { LinkedHashSet() }.add(address)
                    }
                }
            }
        }

        /**
         * Every instance with an SRV record. Of its A records, the one the answer came from wins, then any but a
         * link-local one (an AirPort Express lists 169.254.x.x too); with none, the answer's sender.
         */
        fun receivers(): List<AirPlayReceiver> = instances.mapNotNull { instance ->
            val (target, port) = services[instance] ?: return@mapNotNull null
            val sender = senders[instance]
            val known = addresses[target].orEmpty()
            val host = sender?.takeIf { it in known }
                ?: known.firstOrNull { !it.startsWith("169.254.") }
                ?: known.firstOrNull()
                ?: sender
                ?: return@mapNotNull null
            val txt = texts[instance].orEmpty()
            val name = instance.removeSuffix(".$SERVICE")
            AirPlayReceiver(
                id = txt["deviceid"]?.takeIf { it.isNotBlank() } ?: name,
                name = name,
                host = host,
                port = port,
                features = AirPlayReceiver.parseFeatures(txt["features"] ?: txt["ft"]),
                flags = (txt["flags"] ?: txt["sf"])?.let(AirPlayReceiver::parseHex) ?: 0,
                model = txt["model"]?.takeIf { it.isNotBlank() },
            )
        }
    }

    private class DnsReader(private val data: ByteArray) {
        private var position = 0

        class Header(val questions: Int, val records: Int)

        class Record(val name: String, val type: Int, val dataOffset: Int, val dataLength: Int)

        fun header(): Header {
            require(data.size >= 12) { "Short DNS packet" }
            position = 12
            return Header(u16(4), u16(6) + u16(8) + u16(10))
        }

        fun skipQuestion() {
            position = skipName(position) + 4
        }

        fun record(): Record {
            val name = name(position)
            position = skipName(position)
            val type = u16(position)
            val length = u16(position + 8)
            val offset = position + 10
            require(offset + length <= data.size) { "DNS record runs past the packet" }
            position = offset + length
            return Record(name, type, offset, length)
        }

        fun u16(offset: Int): Int {
            require(offset + 2 <= data.size) { "DNS packet cut short" }
            return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        }

        fun bytes(offset: Int, length: Int): ByteArray = data.copyOfRange(offset, offset + length)

        /** The (possibly compressed) name at [start], labels joined with dots. */
        fun name(start: Int): String {
            val labels = ArrayList<String>()
            var offset = start
            var jumps = 0
            while (true) {
                require(offset < data.size) { "DNS name runs past the packet" }
                val length = data[offset].toInt() and 0xFF
                when {
                    length == 0 -> return labels.joinToString(".")

                    length and 0xC0 == 0xC0 -> {
                        require(++jumps < MAX_JUMPS) { "DNS name compression loops" }
                        offset = ((length and 0x3F) shl 8) or (data.getOrNull(offset + 1)?.toInt()?.and(0xFF) ?: 0)
                    }

                    else -> {
                        require(offset + 1 + length <= data.size) { "DNS label runs past the packet" }
                        labels.add(String(data, offset + 1, length, Charsets.UTF_8))
                        offset += 1 + length
                    }
                }
            }
        }

        private fun skipName(start: Int): Int {
            var offset = start
            while (true) {
                require(offset < data.size) { "DNS name runs past the packet" }
                val length = data[offset].toInt() and 0xFF
                when {
                    length == 0 -> return offset + 1
                    length and 0xC0 == 0xC0 -> return offset + 2
                    else -> offset += 1 + length
                }
            }
        }

        fun texts(offset: Int, length: Int): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            var at = offset
            while (at < offset + length) {
                val size = data[at].toInt() and 0xFF
                require(at + 1 + size <= offset + length) { "TXT string runs past its record" }
                val entry = String(data, at + 1, size, Charsets.UTF_8)
                val key = entry.substringBefore('=').lowercase()
                if (key.isNotEmpty() && key !in result) result[key] = entry.substringAfter('=', "")
                at += 1 + size
            }
            return result
        }

        private companion object {
            const val MAX_JUMPS = 32
        }
    }

    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33
}
