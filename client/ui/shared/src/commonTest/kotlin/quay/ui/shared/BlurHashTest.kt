package quay.ui.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class BlurHashTest {
    @Test
    fun referencePixels() {
        // RGBA output of the TypeScript blurhash 2.0.5 decoder at 4 by 3, converted to opaque ARGB.
        val expected = longArrayOf(
            0xFF87A4B1, 0xFFA1ADB1, 0xFFB5B4AB, 0xFFA0ACAE,
            0xFF7C9AA9, 0xFF94949A, 0xFFA49186, 0xFF92989B,
            0xFF7C909A, 0xFF908684, 0xFFA38268, 0xFF948C86,
        ).map { it.toInt() }.toIntArray()
        assertContentEquals(expected, decodeBlurHash("LEHV6nWB2yk8pyo0adR*.7kCMdnj", 4, 3))
    }

    @Test
    fun invalidPreviewsFallBackToTheSurface() {
        for (hash in listOf("", "L00000", "00000!", "~~~~~~", "00~~~~")) {
            assertNull(decodeBlurHash(hash, 4, 3))
        }
    }
}
