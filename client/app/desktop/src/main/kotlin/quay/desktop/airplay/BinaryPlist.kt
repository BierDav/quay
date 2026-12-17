package quay.desktop.airplay

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.time.Instant

/**
 * Apple's binary property list ("bplist00"), the body format of AirPlay's control requests and answers.
 *
 * Values map to Kotlin as: dictionary to `Map<String, Any?>`, array to `List<Any?>`, string to [String], integer
 * to [Long] (or [BigInteger] past 64 bits), real to [Double], boolean to [Boolean], data to [ByteArray], date to
 * [Instant], UID to [Long], and null to `null`. [encode] also takes [Int] and [Float].
 */
internal object BinaryPlist {
    private val MAGIC = "bplist00".toByteArray(Charsets.US_ASCII)
    private const val TRAILER_SIZE = 32
    private const val APPLE_EPOCH_SECONDS = 978_307_200L

    /** Whether [data] starts like a binary property list. */
    fun isBinaryPlist(data: ByteArray): Boolean =
        data.size >= MAGIC.size + TRAILER_SIZE && data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)

    /** Decodes the top object of [data]. */
    fun decode(data: ByteArray): Any? {
        require(isBinaryPlist(data)) { "Not a binary property list" }
        val trailer = ByteBuffer.wrap(data, data.size - TRAILER_SIZE, TRAILER_SIZE)
        trailer.position(trailer.position() + 6)
        val offsetSize = trailer.get().toInt() and 0xFF
        val refSize = trailer.get().toInt() and 0xFF
        val count = trailer.getLong()
        val top = trailer.getLong()
        val tableOffset = trailer.getLong()
        require(count in 1..Int.MAX_VALUE && top in 0 until count) { "Bad property list trailer" }
        require(tableOffset + count * offsetSize <= data.size - TRAILER_SIZE) { "Bad property list offset table" }
        val offsets = IntArray(count.toInt()) { index ->
            readUnsigned(data, (tableOffset + index * offsetSize).toInt(), offsetSize).toInt()
        }
        return Decoder(data, offsets, refSize).read(top.toInt(), depth = 0)
    }

    /** Encodes [value] (see the class for the types it takes). */
    fun encode(value: Any?): ByteArray = Encoder().encode(value)

    private fun readUnsigned(data: ByteArray, offset: Int, size: Int): Long {
        require(offset >= 0 && offset + size <= data.size) { "Property list read past its end" }
        var result = 0L
        for (i in 0 until size) result = (result shl 8) or (data[offset + i].toLong() and 0xFF)
        return result
    }

    private class Decoder(private val data: ByteArray, private val offsets: IntArray, private val refSize: Int) {
        fun read(ref: Int, depth: Int): Any? {
            require(ref in offsets.indices) { "Property list reference $ref out of range" }
            require(depth < MAX_DEPTH) { "Property list nested too deep" }
            val offset = offsets[ref]
            require(offset in data.indices) { "Property list object offset out of range" }
            val marker = data[offset].toInt() and 0xFF
            val low = marker and 0x0F
            return when (marker shr 4) {
                0x0 -> if (marker == 0x08 || marker == 0x09) marker == 0x09 else null
                0x1 -> readInteger(offset + 1, 1 shl low)
                0x2 -> readReal(offset + 1, 1 shl low)
                0x3 -> Instant.ofEpochMilli(((readReal(offset + 1, 8) + APPLE_EPOCH_SECONDS) * 1000).toLong())
                0x8 -> readUnsigned(data, offset + 1, low + 1)
                else -> readSized(marker, offset, depth)
            }
        }

        /** Data, strings, arrays and dictionaries: a count, then their bytes or references. */
        private fun readSized(marker: Int, offset: Int, depth: Int): Any {
            val (length, start) = lengthAndStart(offset, marker and 0x0F)
            return when (marker shr 4) {
                0x4 -> slice(start, length)

                0x5 -> String(slice(start, length), Charsets.US_ASCII)

                0x6 -> String(slice(start, length * 2), Charsets.UTF_16BE)

                0xA -> List(length) { read(ref(start, it), depth + 1) }

                0xD -> LinkedHashMap<String, Any?>().apply {
                    for (i in 0 until length) {
                        val key = read(ref(start, i), depth + 1)
                        put(key as? String ?: key.toString(), read(ref(start, length + i), depth + 1))
                    }
                }

                else -> throw IllegalArgumentException("Unknown property list marker 0x${marker.toString(16)}")
            }
        }

        private fun ref(start: Int, index: Int): Int = readUnsigned(data, start + index * refSize, refSize).toInt()

        private fun slice(start: Int, length: Int): ByteArray {
            require(length >= 0 && start + length <= data.size) { "Property list value runs past its end" }
            return data.copyOfRange(start, start + length)
        }

        private fun lengthAndStart(offset: Int, low: Int): Pair<Int, Int> {
            if (low != 0x0F) return low to offset + 1
            val marker = data[offset + 1].toInt() and 0xFF
            require(marker shr 4 == 0x1) { "Bad property list length" }
            val size = 1 shl (marker and 0x0F)
            val length = readInteger(offset + 2, size)
            require(length is Long && length in 0..Int.MAX_VALUE) { "Bad property list length" }
            return length.toInt() to offset + 2 + size
        }

        private fun readInteger(offset: Int, size: Int): Any = when (size) {
            1, 2, 4 -> readUnsigned(data, offset, size)
            8 -> readUnsigned(data, offset, 8)
            16 -> BigInteger(slice(offset, 16)).let { if (it.bitLength() < 64) it.toLong() else it }
            else -> throw IllegalArgumentException("Bad property list integer size $size")
        }

        private fun readReal(offset: Int, size: Int): Double = when (size) {
            4 -> Float.fromBits(readUnsigned(data, offset, 4).toInt()).toDouble()
            8 -> Double.fromBits(readUnsigned(data, offset, 8))
            else -> throw IllegalArgumentException("Bad property list real size $size")
        }
    }

    private class Encoder {
        private val objects = ArrayList<ByteArray>()
        private var refSize = 1

        fun encode(value: Any?): ByteArray {
            refSize = sizeFor(countObjects(value).toLong())
            add(value)
            val out = ByteArrayOutputStream()
            out.write(MAGIC)
            val offsets = LongArray(objects.size)
            objects.forEachIndexed { index, bytes ->
                offsets[index] = out.size().toLong()
                out.write(bytes)
            }
            val tableOffset = out.size().toLong()
            val offsetSize = sizeFor(tableOffset)
            for (offset in offsets) out.write(bigEndian(offset, offsetSize))
            val trailer = ByteBuffer.allocate(TRAILER_SIZE)
            trailer.position(6)
            trailer.put(offsetSize.toByte()).put(refSize.toByte())
            trailer.putLong(objects.size.toLong()).putLong(0).putLong(tableOffset)
            out.write(trailer.array())
            return out.toByteArray()
        }

        private fun countObjects(value: Any?): Int = when (value) {
            is Map<*, *> -> 1 + value.entries.sumOf { 1 + countObjects(it.value) }
            is List<*> -> 1 + value.sumOf { countObjects(it) }
            is Array<*> -> 1 + value.sumOf { countObjects(it) }
            else -> 1
        }

        /** Adds [value] and everything in it; returns its reference. */
        private fun add(value: Any?): Int {
            val index = objects.size
            objects.add(ByteArray(0))
            objects[index] = when (value) {
                null -> byteArrayOf(0x00)

                is Boolean -> byteArrayOf(if (value) 0x09 else 0x08)

                is Int -> integer(value.toLong())

                is Long -> integer(value)

                is Float, is Double -> byteArrayOf(0x23) + bigEndian((value as Number).toDouble().toRawBits(), 8)

                is Instant -> byteArrayOf(0x33) +
                    bigEndian((value.toEpochMilli() / 1000.0 - APPLE_EPOCH_SECONDS).toRawBits(), 8)

                is ByteArray -> header(0x4, value.size) + value

                is String -> string(value)

                is List<*> -> container(0xA, value.size, value.map { add(it) })

                is Array<*> -> container(0xA, value.size, value.map { add(it) })

                is Map<*, *> -> {
                    val keys = value.keys.map { add(it.toString()) }
                    val values = value.values.map { add(it) }
                    container(0xD, value.size, keys + values)
                }

                else -> throw IllegalArgumentException("Cannot put ${value::class.simpleName} in a property list")
            }
            return index
        }

        private fun container(kind: Int, count: Int, refs: List<Int>): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(header(kind, count))
            for (ref in refs) out.write(bigEndian(ref.toLong(), refSize))
            return out.toByteArray()
        }

        private fun string(value: String): ByteArray {
            val ascii = value.all { it.code < 0x80 }
            return if (ascii) {
                header(0x5, value.length) + value.toByteArray(Charsets.US_ASCII)
            } else {
                header(0x6, value.length) + value.toByteArray(Charsets.UTF_16BE)
            }
        }

        private fun integer(value: Long): ByteArray = when {
            value < 0 -> byteArrayOf(0x13) + bigEndian(value, 8)
            value <= 0xFF -> byteArrayOf(0x10, value.toByte())
            value <= 0xFFFF -> byteArrayOf(0x11) + bigEndian(value, 2)
            value <= 0xFFFF_FFFFL -> byteArrayOf(0x12) + bigEndian(value, 4)
            else -> byteArrayOf(0x13) + bigEndian(value, 8)
        }

        private fun header(kind: Int, count: Int): ByteArray = if (count < 0x0F) {
            byteArrayOf(((kind shl 4) or count).toByte())
        } else {
            byteArrayOf(((kind shl 4) or 0x0F).toByte()) + integer(count.toLong())
        }

        private fun sizeFor(max: Long): Int = when {
            max <= 0xFF -> 1
            max <= 0xFFFF -> 2
            max <= 0xFFFF_FFFFL -> 4
            else -> 8
        }

        private fun bigEndian(value: Long, size: Int): ByteArray =
            ByteArray(size) { i -> (value shr (8 * (size - 1 - i))).toByte() }
    }

    private const val MAX_DEPTH = 64
}
