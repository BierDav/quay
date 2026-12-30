package quay.ui.shared.pairing

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QrCodeTest {
    @Test
    fun reedSolomonMatchesTheStandardsExample() {
        // "HELLO WORLD" as a 1-M code: its 16 data codewords and the 10 error correction codewords they get.
        val data = intArrayOf(32, 91, 11, 120, 209, 114, 220, 77, 67, 64, 236, 17, 236, 17, 236, 17)
        val ecc = QrCode.reedSolomonRemainder(data, QrCode.reedSolomonDivisor(10))
        assertContentEquals(intArrayOf(196, 35, 39, 119, 235, 215, 231, 226, 93, 23), ecc)
    }

    @Test
    fun picksTheSmallestVersionThatFits() {
        assertEquals(1, QrCode.encode("https://q.at/p")?.version)
        val pairing = assertNotNull(QrCode.encode("https://quay.example.org/pair?code=ABCD-EFGH"))
        assertEquals(4, pairing.version)
        assertEquals(33, pairing.size)
        assertEquals(10, QrCode.encode("x".repeat(213))?.version)
        assertNull(QrCode.encode("x".repeat(214)))
    }

    @Test
    fun drawsFinderPatternsAndFormatInformation() {
        val code = assertNotNull(QrCode.encode("https://quay.example.org/pair?code=ABCD-EFGH"))
        val n = code.size
        for ((cx, cy) in listOf(3 to 3, n - 4 to 3, 3 to n - 4)) {
            for (d in -3..3) {
                assertTrue(code[cx + d, cy - 3] && code[cx + d, cy + 3], "finder ring at $cx,$cy")
                assertTrue(code[cx, cy], "finder center at $cx,$cy")
            }
            assertTrue(!code[cx - 2, cy] && !code[cx + 2, cy], "finder gap at $cx,$cy")
        }
        assertTrue(code[8, n - 8], "dark module")
        // Both copies of the format information read back as level M with the chosen mask.
        val first = (0..5).map { code[8, it] } + code[8, 7] + code[8, 8] + code[7, 8] + (9..14).map { code[14 - it, 8] }
        val second = (0..7).map { code[n - 1 - it, 8] } + (8..14).map { code[8, n - 15 + it] }
        assertEquals(first, second)
        val bits = first.foldIndexed(0) { i, acc, dark -> if (dark) acc or (1 shl i) else acc } xor 0x5412
        assertEquals(0, bits ushr 13, "level M")
        assertEquals(code.mask, (bits ushr 10) and 7)
    }
}
