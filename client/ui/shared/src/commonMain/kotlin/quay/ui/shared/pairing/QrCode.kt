package quay.ui.shared.pairing

/**
 * A QR code (ISO/IEC 18004) of some text in byte mode at error correction level M, versions 1 to 10: up to 213 bytes
 * of UTF-8, plenty for a pairing address. [get] says whether the module in column x, row y is dark; the four-module
 * quiet zone around it is the drawer's to add.
 */
class QrCode private constructor(val version: Int, val mask: Int, private val modules: Array<BooleanArray>) {
    val size: Int get() = modules.size

    operator fun get(x: Int, y: Int): Boolean = modules[y][x]

    companion object {
        /** The smallest code that holds [text], or null when it is too long. */
        fun encode(text: String): QrCode? {
            val bytes = text.encodeToByteArray()
            val version = (1..MAX_VERSION).firstOrNull { bytes.size <= capacity(it) } ?: return null
            val codewords = interleave(version, dataCodewords(version, bytes))
            val best = (0 until MASKS).map { mask -> QrMatrix(version).apply { draw(codewords, mask) } }
                .minBy { it.penalty() }
            return QrCode(version, best.mask, best.modules)
        }

        private fun countBits(version: Int) = if (version < 10) 8 else 16

        private fun capacity(version: Int): Int = (BLOCKS[version].data * 8 - 4 - countBits(version)) / 8

        /** Mode, length, the bytes, a terminator and padding: the data codewords before error correction. */
        private fun dataCodewords(version: Int, bytes: ByteArray): IntArray {
            val bits = BitBuffer()
            bits.append(BYTE_MODE, 4)
            bits.append(bytes.size, countBits(version))
            bytes.forEach { bits.append(it.toInt() and 0xFF, 8) }
            val capacityBits = BLOCKS[version].data * 8
            bits.append(0, minOf(4, capacityBits - bits.size))
            bits.append(0, (8 - bits.size % 8) % 8)
            var pad = 0
            while (bits.size < capacityBits) bits.append(PADS[pad++ % 2], 8)
            return bits.toBytes()
        }

        /** Splits the data into blocks, adds each block's Reed-Solomon codewords and interleaves them all. */
        internal fun interleave(version: Int, data: IntArray): IntArray {
            val layout = BLOCKS[version]
            val shortLength = layout.data / layout.count
            val longBlocks = layout.data % layout.count
            val blocks = mutableListOf<IntArray>()
            var offset = 0
            repeat(layout.count) { i ->
                val length = shortLength + if (i >= layout.count - longBlocks) 1 else 0
                blocks += data.copyOfRange(offset, offset + length)
                offset += length
            }
            val divisor = reedSolomonDivisor(layout.ecPerBlock)
            val ecc = blocks.map { reedSolomonRemainder(it, divisor) }
            val out = ArrayList<Int>(layout.data + layout.count * layout.ecPerBlock)
            for (i in 0..shortLength) blocks.forEach { if (i < it.size) out += it[i] }
            for (i in 0 until layout.ecPerBlock) ecc.forEach { out += it[i] }
            return out.toIntArray()
        }

        internal fun reedSolomonDivisor(degree: Int): IntArray {
            val result = IntArray(degree)
            result[degree - 1] = 1
            var root = 1
            repeat(degree) {
                for (j in 0 until degree) {
                    result[j] = gfMultiply(result[j], root)
                    if (j + 1 < degree) result[j] = result[j] xor result[j + 1]
                }
                root = gfMultiply(root, 2)
            }
            return result
        }

        internal fun reedSolomonRemainder(data: IntArray, divisor: IntArray): IntArray {
            val result = IntArray(divisor.size)
            for (b in data) {
                val factor = b xor result[0]
                result.copyInto(result, 0, 1)
                result[result.size - 1] = 0
                for (i in divisor.indices) result[i] = result[i] xor gfMultiply(divisor[i], factor)
            }
            return result
        }

        /** Multiplication in GF(2^8) modulo x^8 + x^4 + x^3 + x^2 + 1. */
        private fun gfMultiply(x: Int, y: Int): Int {
            var z = 0
            for (i in 7 downTo 0) {
                z = (z shl 1) xor ((z ushr 7) * GF_POLY)
                z = z xor (((y ushr i) and 1) * x)
            }
            return z
        }
    }
}

private const val MAX_VERSION = 10
private const val MASKS = 8
private const val BYTE_MODE = 0b0100
private const val GF_POLY = 0x11D
private val PADS = intArrayOf(0xEC, 0x11)

/** Data codewords, error correction codewords per block and number of blocks at level M. */
private class BlockLayout(val data: Int, val ecPerBlock: Int, val count: Int)

private val BLOCKS = arrayOf(
    BlockLayout(0, 0, 0),
    BlockLayout(16, 10, 1),
    BlockLayout(28, 16, 1),
    BlockLayout(44, 26, 1),
    BlockLayout(64, 18, 2),
    BlockLayout(86, 24, 2),
    BlockLayout(108, 16, 4),
    BlockLayout(124, 18, 4),
    BlockLayout(154, 22, 4),
    BlockLayout(182, 22, 5),
    BlockLayout(216, 26, 5),
)

private val ALIGNMENT = arrayOf(
    intArrayOf(),
    intArrayOf(),
    intArrayOf(6, 18),
    intArrayOf(6, 22),
    intArrayOf(6, 26),
    intArrayOf(6, 30),
    intArrayOf(6, 34),
    intArrayOf(6, 22, 38),
    intArrayOf(6, 24, 42),
    intArrayOf(6, 26, 46),
    intArrayOf(6, 28, 50),
)

private class BitBuffer {
    private val bits = ArrayList<Boolean>()
    val size get() = bits.size

    fun append(value: Int, length: Int) {
        for (i in length - 1 downTo 0) bits += (value ushr i) and 1 == 1
    }

    fun toBytes(): IntArray = IntArray(bits.size / 8) { i ->
        (0 until 8).fold(0) { acc, j -> (acc shl 1) or if (bits[i * 8 + j]) 1 else 0 }
    }
}

/** The module grid while a code is drawn: function patterns, then the codewords under a mask. */
private class QrMatrix(val version: Int) {
    val size = version * 4 + 17
    val modules = Array(size) { BooleanArray(size) }
    private val function = Array(size) { BooleanArray(size) }
    var mask = 0
        private set

    private fun set(x: Int, y: Int, dark: Boolean) {
        modules[y][x] = dark
        function[y][x] = true
    }

    fun draw(codewords: IntArray, mask: Int) {
        this.mask = mask
        for (i in 0 until size) {
            set(6, i, i % 2 == 0)
            set(i, 6, i % 2 == 0)
        }
        finder(3, 3)
        finder(size - 4, 3)
        finder(3, size - 4)
        val positions = ALIGNMENT[version]
        val last = positions.lastIndex
        for (i in positions.indices) {
            for (j in positions.indices) {
                val corner = (i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0)
                if (!corner) alignment(positions[i], positions[j])
            }
        }
        formatBits(mask)
        versionBits()
        codewords(codewords)
        applyMask(mask)
    }

    private fun finder(cx: Int, cy: Int) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                val distance = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                if (x in 0 until size && y in 0 until size) set(x, y, distance != 2 && distance != 4)
            }
        }
    }

    private fun alignment(cx: Int, cy: Int) {
        for (dy in -2..2) {
            for (dx in -2..2) set(cx + dx, cy + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
        }
    }

    /** Level M (00) and the mask, BCH-protected and XORed with 101010000010010, in both copies. */
    private fun formatBits(mask: Int) {
        val data = mask // level M's two bits are 00
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        fun bit(i: Int) = (bits ushr i) and 1 == 1
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6))
        set(8, 8, bit(7))
        set(7, 8, bit(8))
        for (i in 9 until 15) set(14 - i, 8, bit(i))
        for (i in 0 until 8) set(size - 1 - i, 8, bit(i))
        for (i in 8 until 15) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true) // the dark module
    }

    private fun versionBits() {
        if (version < 7) return
        var rem = version
        repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val dark = (bits ushr i) and 1 == 1
            val a = size - 11 + i % 3
            val b = i / 3
            set(a, b, dark)
            set(b, a, dark)
        }
    }

    /** Places the bits in two-module columns, zigzagging up and down from the bottom right, around column 6. */
    private fun codewords(data: IntArray) {
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vertical in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = (right + 1) and 2 == 0
                    val y = if (upward) size - 1 - vertical else vertical
                    if (!function[y][x] && i < data.size * 8) {
                        modules[y][x] = (data[i ushr 3] ushr (7 - (i and 7))) and 1 == 1
                        i++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (!function[y][x] && masked(mask, x, y)) modules[y][x] = !modules[y][x]
            }
        }
    }

    @Suppress("MagicNumber")
    private fun masked(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (x / 3 + y / 2) % 2 == 0
        5 -> x * y % 2 + x * y % 3 == 0
        6 -> (x * y % 2 + x * y % 3) % 2 == 0
        else -> ((x + y) % 2 + x * y % 3) % 2 == 0
    }

    /** The standard's penalty score: long runs, 2x2 blocks, finder look-alikes and an uneven dark share. */
    @Suppress("MagicNumber")
    fun penalty(): Int {
        var score = 0
        val lines = List(size) { y -> BooleanArray(size) { x -> modules[y][x] } } +
            List(size) { x -> BooleanArray(size) { y -> modules[y][x] } }
        for (line in lines) {
            var run = 1
            for (i in 1..line.size) {
                if (i < line.size && line[i] == line[i - 1]) {
                    run++
                } else {
                    if (run >= 5) score += run - 2
                    run = 1
                }
            }
            for (i in 0..line.size - 11) {
                if (FINDER_LIKE.any { pattern -> pattern.indices.all { line[i + it] == pattern[it] } }) score += 40
            }
        }
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y][x]
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) score += 3
            }
        }
        val dark = modules.sumOf { row -> row.count { it } }
        val total = size * size
        val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
        return score + k * 10
    }
}

private val FINDER_LIKE = listOf(
    booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false),
    booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true),
)
