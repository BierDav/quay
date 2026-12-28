package quay.ui.player

import quay.data.model.VideoDetail

/** What choosing a track of this kind is called in the usage data. */
val PlayerTrackKind.usageAction: String
    get() = when (this) {
        PlayerTrackKind.AUDIO -> "audio"
        PlayerTrackKind.TEXT -> "subtitles"
    }

/** How a video plays, for the usage data: the picture shown, [width] × [height], and the file it is of ([stored]). */
fun usageDetails(stored: VideoDetail?, width: Int, height: Int, speed: Float): Map<String, Any> = buildMap {
    if (width > 0 && height > 0) {
        put("video.width", width)
        put("video.height", height)
    }
    put("speed", speed)
    val file = stored?.video ?: return@buildMap
    put("file.codec", file.codec)
    put("file.width", file.width)
    put("file.height", file.height)
    put("file.hdr", file.hdrFormat ?: if (file.hdr) "hdr" else "sdr")
}
