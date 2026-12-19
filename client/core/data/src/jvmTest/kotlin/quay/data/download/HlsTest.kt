@file:Suppress("StringShouldBeRawString") // Playlists read best with their line breaks spelled out.

package quay.data.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HlsTest {
    @Test
    fun keepsCachedMediaWhenThePlaylistAddsAnInitSection() {
        val original = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6,\na.m4s\n"
        val grown = original + "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"next.mp4\"\n#EXTINF:6,\nb.m4s\n"

        assertTrue(Hls.continues(original, grown))
        assertTrue(Hls.continues(grown, grown + "#EXT-X-ENDLIST\n"))
        assertFalse(Hls.continues(original, grown.replace("init.mp4", "changed.mp4")))
    }

    @Test
    fun keepsCachedMediaWhenTheMasterGainsAVariant() {
        val original = FakeHlsServer.MASTER
        val backfilled = original + "#EXT-X-STREAM-INF:BANDWIDTH=600000\nfallback.m3u8\n"

        assertTrue(Hls.continues(original, backfilled))
        assertFalse(Hls.continues(backfilled, original))
        assertFalse(Hls.continues(original, backfilled.replace("main.m3u8", "other.m3u8")))
    }

    @Test
    fun parsesTheMasterPlaylistsRenditions() {
        val master = Hls.parseMaster(FakeHlsServer.MASTER)
        assertEquals(listOf(HlsVariant("main.m3u8", 2_000_000, "audio", "subtitles")), master.variants)
        assertEquals(
            listOf("AUDIO" to "audio-0.m3u8", "AUDIO" to "audio-1.m3u8", "SUBTITLES" to "subtitles-0.m3u8"),
            master.renditions.map { it.type to it.uri },
        )
    }

    @Test
    fun estimatesThePackageFromTheAverageBitRateOverTheDuration() {
        val media = Hls.parseMedia("#EXTM3U\n#EXTINF:6.0,\na.m4s\n#EXTINF:4.0,\nb.m4s\n#EXT-X-ENDLIST\n")
        val line = "#EXT-X-STREAM-INF:BANDWIDTH=3000000,AVERAGE-BANDWIDTH=2000000,AUDIO=\"audio\""
        val variant = Hls.parseMaster("#EXTM3U\n$line\nmain.m3u8\n").variants.single()
        assertEquals(2_000_000L, variant.averageBandwidth)
        // 2 Mbit/s for 10 s.
        assertEquals(2_500_000L, HlsPackage.estimateBytes(variant, media))
        // Without an average, the peak.
        assertEquals(3_750_000L, HlsPackage.estimateBytes(variant.copy(averageBandwidth = null), media))
    }

    @Test
    fun parsesInitSectionsAndTheTimeline() {
        val media = Hls.parseMedia(
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:6.0,\na.m4s\n#EXTINF:4.5,\nb.m4s\n#EXT-X-ENDLIST\n",
        )
        assertEquals(listOf("init.mp4"), media.initUris)
        assertEquals(listOf(HlsSegment("a.m4s", 0.0, 6.0), HlsSegment("b.m4s", 6.0, 4.5)), media.segments)
    }

    @Test
    fun rewritesUrisAndDropsWhatItDoesNotKeep() {
        val master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"x/a.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2\nhigh.m3u8\n"
        val rewritten = Hls.rewrite(master) { mapOf("x/a.m3u8" to "a.m3u8", "high.m3u8" to "high.m3u8")[it] }
        assertEquals(
            "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=2\nhigh.m3u8\n",
            rewritten,
        )
    }

    @Test
    fun resolvesUrisLikeAPlayer() {
        val base = "https://quay.test/stream/token/master.m3u8?x=1"
        assertEquals("https://quay.test/stream/token/main.m3u8", resolveUrl(base, "main.m3u8"))
        assertEquals("https://quay.test/stream/other.m3u8", resolveUrl(base, "../other.m3u8"))
        assertEquals("https://quay.test/root.m3u8", resolveUrl(base, "/root.m3u8"))
        assertEquals("https://cdn.test/a.m4s", resolveUrl(base, "https://cdn.test/a.m4s"))
        assertEquals("https://cdn.test/a.m4s", resolveUrl(base, "//cdn.test/a.m4s"))
    }

    @Test
    fun givesEveryUriAFlatNameOfItsOwn() {
        val names = LocalNames(reserved = setOf("quay.m3u8"))
        assertEquals("seg.m4s", names.nameFor("a/seg.m4s", key = "a"))
        assertEquals("file-1.m4s", names.nameFor("b/seg.m4s", key = "b"))
        assertEquals("seg.m4s", names.nameFor("a/seg.m4s", key = "a"))
        assertEquals("file-2.m3u8", names.nameFor("quay.m3u8"))
        assertEquals("file-3.m4s", names.nameFor("../.hidden.m4s"))
    }
}
