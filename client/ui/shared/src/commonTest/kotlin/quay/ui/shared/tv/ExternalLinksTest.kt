package quay.ui.shared.tv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun `links to other sites leave the app`() {
        val app = "https://quay.quickme.at"
        assertTrue(leavesApp("https://www.youtube.com/watch?v=dQw4w9WgXcQ", app))
        assertTrue(leavesApp("https://www.themoviedb.org/movie/603", app))
        // The identity provider is another origin too, even on the same domain.
        assertTrue(leavesApp("https://auth.quickme.at/sign-in", app))
        assertTrue(leavesApp("http://quay.quickme.at/", app))
    }

    @Test
    fun `the app's own pages and non-web addresses stay in the app`() {
        val app = "https://quay.quickme.at"
        assertFalse(leavesApp("https://quay.quickme.at/pair?code=1234", app))
        assertFalse(leavesApp("https://Quay.QuickMe.at:443/", app))
        assertFalse(leavesApp("/pair", app))
        assertFalse(leavesApp("javascript:alert(1)", app))
    }
}
