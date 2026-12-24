@file:Suppress("StringShouldBeRawString") // Playlists read best with their line breaks spelled out.

package quay.data.download

import kotlinx.coroutines.runBlocking
import quay.data.model.Resolution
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
    fun keepsCachedMediaWhenAnUploadOffersItsSmallPictureOnceItIsReady() {
        // The server lists the small picture first, with either group of tracks.
        val ready = FakeHlsServer.SURROUND_MASTER.lines().joinToString("\n") { line ->
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                "${line.replace("BANDWIDTH=2", "BANDWIDTH=1")}\nfallback.m3u8\n$line"
            } else {
                line
            }
        }

        val pictures = Hls.parseMaster(ready).variants.map { it.uri }
        assertEquals(listOf("fallback.m3u8", "main.m3u8", "fallback.m3u8", "main.m3u8"), pictures)
        assertTrue(Hls.continues(FakeHlsServer.SURROUND_MASTER, ready))
    }

    @Test
    fun keepsCachedMediaWhenSurroundSoundComesAndGoes() {
        assertTrue(Hls.continues(FakeHlsServer.MASTER, FakeHlsServer.SURROUND_MASTER))
        assertTrue(Hls.continues(FakeHlsServer.SURROUND_MASTER, FakeHlsServer.MASTER))
        assertFalse(
            Hls.continues(FakeHlsServer.SURROUND_MASTER, FakeHlsServer.MASTER.replace("audio-1.m3u8", "b.m3u8")),
        )
    }

    @Test
    fun countsRenditionsOfThePictureNotOfTheSound() {
        val variants = { stereo: Long, surround: Long, name: String ->
            "#EXT-X-STREAM-INF:BANDWIDTH=$stereo,AUDIO=\"group_audio\"\n$name.m3u8\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=$surround,AUDIO=\"group_surround\"\n$name.m3u8\n"
        }
        val one = Hls.parseMaster("#EXTM3U\n" + variants(7_000, 7_600, "main"))
        assertEquals(1, one.videoRenditions)
        assertEquals(null, one.fallbackBandwidth)
        val two = Hls.parseMaster("#EXTM3U\n" + variants(2_000, 2_600, "fallback") + variants(7_000, 7_600, "main"))
        assertEquals(2, two.videoRenditions)
        assertEquals(2_600L, two.fallbackBandwidth)
    }

    @Test
    fun asksTheServerForWhatTheDeviceCanPlay() {
        val url = "https://quay.test/stream/token/master.m3u8"
        assertEquals(url, masterAddress(url, surround = false))
        assertEquals("$url?surround=true", masterAddress(url, surround = true))
        assertEquals("$url?surround=only", masterAddress(url, sound = "only"))
        assertEquals("$url?surround=true&failover=true", masterAddress(url, surround = true, failover = true))
        assertEquals("$url?t=1&failover=true", masterAddress("$url?t=1", surround = false, failover = true))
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
    fun listsOneResolutionAloneWithEverySoundAndWholeAddresses() = runBlocking<Unit> {
        val server = FakeHlsServer()
        // As the server lists a package for the Mac: either sound, the small picture twice, no codecs for the full one.
        server.files["master.m3u8"] = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_audio",NAME="audio_1",URI="audio-0.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="group_surround",NAME="audio_1",URI="eac3-0.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1280x536,CODECS="avc1.64001f,mp4a.40.2",AUDIO="group_audio"
            fallback.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1280x536,CODECS="avc1.64001f,mp4a.40.2",AUDIO="group_audio_retry"
            fallback.m3u8?retry=1
            #EXT-X-STREAM-INF:BANDWIDTH=7000,RESOLUTION=1920x804,AUDIO="group_audio"
            main.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=7600,RESOLUTION=1920x804,AUDIO="group_surround"
            main.m3u8
        """.trimIndent().encodeToByteArray()
        val http = HlsHttp(server.client)
        val at = "https://quay.test/stream/token-1"

        val full = http.masterAlone("$at/master.m3u8?failover=true", Resolution.FULL_HD, startMs = 90_050)
        val sound = listOf("$at/audio-0.m3u8", "$at/eac3-0.m3u8")
        assertEquals(listOf("$at/main.m3u8", "$at/main.m3u8"), Hls.parseMaster(full).variants.map { it.uri })
        assertEquals(sound, Hls.parseMaster(full).renditions.map { it.uri })
        assertFalse("1280x536" in full)
        assertEquals("#EXT-X-START:TIME-OFFSET=90.050,PRECISE=YES", full.lines()[1])

        val small = Hls.parseMaster(http.masterAlone("$at/master.m3u8", Resolution.HD, startMs = 0))
        assertEquals(listOf("$at/fallback.m3u8", "$at/fallback.m3u8?retry=1"), small.variants.map { it.uri })
        assertEquals(listOf(Resolution.HD, Resolution.HD), small.variants.map { it.resolution })
        assertEquals(sound, small.renditions.map { it.uri })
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
}
