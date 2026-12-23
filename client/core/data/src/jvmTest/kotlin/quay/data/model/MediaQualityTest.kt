package quay.data.model

import kotlin.test.Test
import kotlin.test.assertEquals

class MediaQualityTest {
    @Test
    fun namesAPictureByWhicheverSideIsWhole() {
        val sizes = mapOf(
            (3840 to 2160) to Resolution.FOUR_K,
            // A wide film with its bars cut off.
            (3840 to 1600) to Resolution.FOUR_K,
            // An old one.
            (2880 to 2160) to Resolution.FOUR_K,
            (2560 to 1440) to Resolution.TWO_K,
            (2048 to 858) to Resolution.TWO_K,
            (1920 to 1080) to Resolution.FULL_HD,
            (1920 to 800) to Resolution.FULL_HD,
            (1440 to 1080) to Resolution.FULL_HD,
            (1280 to 720) to Resolution.HD,
            (1280 to 534) to Resolution.HD,
            (960 to 720) to Resolution.HD,
            (1024 to 576) to Resolution.SD,
            (720 to 480) to Resolution.SD,
        )
        assertEquals(sizes, sizes.mapValues { (size, _) -> Resolution.of(size.first, size.second) })
    }

    @Test
    fun takesTheBestOfEveryEpisode() {
        val quality = MediaQuality.of(
            listOf(
                VideoInfo("h264", 1280, 720),
                VideoInfo("hevc", 3840, 1600, hdr = true, hdrFormat = "hdr10"),
                VideoInfo("hevc", 1920, 1080, hdr = true, hdrFormat = "dolby_vision"),
            ),
            listOf(
                Track("de", group = "stereo", codec = "aac", channels = 2),
                Track("de", group = "surround", codec = "eac3", channels = 8),
                Track("en", group = "surround", codec = "eac3", channels = 6, atmos = true),
            ),
        )
        assertEquals(
            MediaQuality(Resolution.FOUR_K, DynamicRange.DOLBY_VISION, SurroundSound(6, atmos = true)),
            quality,
        )
    }

    @Test
    fun claimsNothingForOlderPackages() {
        val quality = MediaQuality.of(
            listOf(VideoInfo("h264", 1920, 1080)),
            // Recorded without a group: its surround sound was mixed down to stereo.
            listOf(Track("en", codec = "aac", channels = 2)),
        )
        assertEquals(MediaQuality(Resolution.FULL_HD), quality)
        assertEquals(MediaQuality(), MediaQuality.of(emptyList(), emptyList()))
    }

    @Test
    fun hdrOfAnUnknownKindIsHdr() {
        assertEquals(
            DynamicRange.HDR,
            MediaQuality.of(listOf(VideoInfo("hevc", 1, 1, hdr = true)), emptyList()).dynamicRange,
        )
    }
}
