package quay.desktop.airplay

import java.io.ByteArrayOutputStream

/**
 * TLV8, the type-length-value encoding of HomeKit pairing messages: one type byte, one length byte, then that many
 * value bytes. A value longer than 255 bytes goes out as consecutive items of the same type that the reader joins
 * again.
 */
internal object Tlv8 {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val STATE = 0x06
    const val ERROR = 0x07
    const val BACK_OFF = 0x08
    const val SIGNATURE = 0x0A
    const val FLAGS = 0x13

    /** The Flags value that asks for transient pairing (no long-term keys, the fixed code 3939). */
    const val FLAG_TRANSIENT = 0x10

    /** The Error value for a wrong code or a bad proof. */
    const val ERROR_AUTHENTICATION = 0x02

    private const val MAX_CHUNK = 255

    /** Encodes [items] in order, splitting long values. */
    fun encode(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in items) {
            if (value.isEmpty()) {
                out.write(type)
                out.write(0)
                continue
            }
            var offset = 0
            while (offset < value.size) {
                val size = minOf(MAX_CHUNK, value.size - offset)
                out.write(type)
                out.write(size)
                out.write(value, offset, size)
                offset += size
            }
        }
        return out.toByteArray()
    }

    /** Decodes [data] into a map by type; values of a type that comes more than once are joined, as pyatv does. */
    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val result = LinkedHashMap<Int, ByteArray>()
        var pos = 0
        while (pos < data.size) {
            require(pos + 2 <= data.size) { "TLV8 item header cut short at $pos" }
            val type = data[pos].toInt() and 0xFF
            val length = data[pos + 1].toInt() and 0xFF
            require(pos + 2 + length <= data.size) { "TLV8 item $type cut short" }
            val value = data.copyOfRange(pos + 2, pos + 2 + length)
            result[type] = result[type]?.plus(value) ?: value
            pos += 2 + length
        }
        return result
    }
}
