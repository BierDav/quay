package quay.data.model

/** How sharp a picture is, by the names people know, worst first. */
enum class Resolution {
    SD,
    HD,
    FULL_HD,
    TWO_K,
    FOUR_K,
    ;

    companion object {
        /**
         * The name of a picture of [width] by [height]. Quay cuts black bars off, so a wide film has fewer lines than
         * its name usually stands for (1920×800 is Full HD), and an old show fewer columns (1440×1080 is, too):
         * whichever side comes closer names it.
         */
        fun of(width: Int, height: Int): Resolution = when {
            width >= 3200 || height >= 1800 -> FOUR_K
            width >= 2000 || height >= 1300 -> TWO_K
            width >= 1700 || height >= 1000 -> FULL_HD
            width >= 1200 || height >= 700 -> HD
            else -> SD
        }
    }
}

/** The kind of high dynamic range a picture has, worst first. */
enum class DynamicRange {
    /** HDR10 or HLG. */
    HDR,
    DOLBY_VISION,
}

/** Sound with more than two [channels], or Dolby [atmos], which places it freely. The server keeps all of it Dolby. */
data class SurroundSound(val channels: Int, val atmos: Boolean)

/**
 * The best a title has to play: of a film's video, or of all episodes of a show together, so one episode in 4K
 * and another with Dolby Atmos make a show with both. Null is unknown, or nothing better than the ordinary.
 */
data class MediaQuality(
    val resolution: Resolution? = null,
    val dynamicRange: DynamicRange? = null,
    val sound: SurroundSound? = null,
) {
    companion object {
        /** The quality of the ready videos whose pictures are [videos] and whose audio tracks are [tracks]. */
        fun of(videos: List<VideoInfo>, tracks: List<Track>): MediaQuality = MediaQuality(
            resolution = videos.filter { it.width > 0 && it.height > 0 }
                .maxOfOrNull { Resolution.of(it.width, it.height) },
            dynamicRange = videos.mapNotNull { it.dynamicRange }.maxOrNull(),
            // Packages from before the server kept surround sound have no groups: their tracks are all stereo now.
            sound = tracks.filter { it.group == Track.SURROUND }
                .map { SurroundSound(it.channels ?: 0, it.atmos) }
                .maxWithOrNull(compareBy<SurroundSound>({ it.atmos }, { it.channels })),
        )

        private val VideoInfo.dynamicRange: DynamicRange?
            get() = when {
                !hdr -> null
                hdrFormat == VideoInfo.DOLBY_VISION -> DynamicRange.DOLBY_VISION
                else -> DynamicRange.HDR
            }
    }
}
