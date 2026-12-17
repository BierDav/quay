package quay.desktop

import kotlin.test.Test
import kotlin.test.assertContains

class CallbackPageTest {
    @Test
    fun `the page the browser comes back to says what became of signing in`() {
        assertContains(callbackPage(mapOf("code" to "abc")), "Signed in to Quay")
        assertContains(callbackPage(mapOf("error" to "access_denied")), "does not have access to Quay")
        assertContains(callbackPage(emptyMap()), "Sign-in was cancelled")
    }
}
