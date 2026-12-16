package quay.ui.shared.tv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExternalLinksTest {
    @Test
    fun `web origins are lower case without the default port`() {
        assertEquals("https://www.youtube.com", webOrigin("HTTPS://WWW.YouTube.com/watch?v=abc"))
        assertEquals("https://quay.example.org", webOrigin("https://quay.example.org:443/"))
        assertEquals("http://tv.local:8080", webOrigin("http://tv.local:8080#top"))
        assertEquals("http://tv.local", webOrigin("http://tv.local:80?x=1"))
        assertEquals("https://tv.local:4443", webOrigin("https://tv.local:4443/"))
        assertEquals("https://quay.example.org", webOrigin("https://quay.example.org"))
    }

    @Test
    fun `anything but an absolute web address has no web origin`() {
        assertNull(webOrigin("/pair?code=1234"))
        assertNull(webOrigin("javascript:alert(1)"))
        assertNull(webOrigin("file:///index.html"))
        assertNull(webOrigin("intent://example.com"))
        assertNull(webOrigin("https://user@evil.example/"))
        assertNull(webOrigin("https:\\\\evil.example"))
        assertNull(webOrigin(""))
    }
}
