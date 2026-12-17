package quay.ui.shared.connect

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PairingCodeTest {
    @Test
    fun `a code is 4 to 8 digits from 0 to 9, as the server takes it`() {
        assertTrue(isPairingCode("4711"))
        assertTrue(isPairingCode("12345678"))
        assertFalse(isPairingCode("123"))
        assertFalse(isPairingCode("123456789"))
        assertFalse(isPairingCode("12ab"))
        // Arabic-Indic digits are digits, but no receiver shows them and the server refuses them.
        assertFalse(isPairingCode("\u0661\u0662\u0663\u0664"))
    }
}
