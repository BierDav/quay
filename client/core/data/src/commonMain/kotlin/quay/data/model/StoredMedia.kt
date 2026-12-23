package quay.data.model

/** A ready video as the server stores it: what it is made of and how much room it takes. */
data class StoredVideo(
    /** The season of an episode; null for a film. */
    val season: Int?,
    val picture: VideoInfo?,
    val audio: List<Track>,
    val subtitles: List<Track>,
    /** What its parts take, or null while the server has not added them up. */
    val storage: VideoStorage?,
    /** The size of the file that was uploaded. */
    val uploadedBytes: Long,
    val seconds: Double?,
)

/** What [videos] videos together take. */
data class StorageUse(
    val videos: Int,
    val parts: VideoStorage,
    val uploadedBytes: Long,
    val seconds: Double,
    /** The seasons of a show with what each takes, in order; empty for a film. */
    val seasons: List<Pair<Int, Long>>,
) {
    val total: Long get() = parts.total

    /** How much smaller than the uploads this is, from 0 to 1, or null if it is not. */
    val saved: Float? get() = (1f - total.toFloat() / uploadedBytes).takeIf { uploadedBytes > 0 && it > 0f }

    /** What the full picture and the smaller one take to stream, on average, in bits a second. */
    val pictureBitrate: Long? get() = bitrate(parts.video)
    val smallBitrate: Long? get() = bitrate(parts.small)

    val bytesPerHour: Long? get() = if (seconds > 0) (total / seconds * SECONDS_PER_HOUR).toLong() else null

    private fun bitrate(bytes: Long) =
        if (seconds > 0 && bytes > 0) (bytes * BITS_PER_BYTE / seconds).toLong() else null

    companion object {
        private const val SECONDS_PER_HOUR = 3600
        private const val BITS_PER_BYTE = 8

        /** What those of [videos] take whose parts the server has added up, or null while there are none. */
        fun of(videos: List<StoredVideo>): StorageUse? {
            val counted = videos.filter { (it.storage?.total ?: 0) > 0 }
            if (counted.isEmpty()) return null
            return StorageUse(
                videos = counted.size,
                parts = counted.mapNotNull { it.storage }.reduce(VideoStorage::plus),
                uploadedBytes = counted.sumOf { it.uploadedBytes },
                // An average needs every length.
                seconds = if (counted.all { (it.seconds ?: 0.0) > 0 }) counted.sumOf { it.seconds ?: 0.0 } else 0.0,
                seasons = counted.filter { it.season != null }.groupBy { it.season ?: 0 }.toList().sortedBy { it.first }
                    .map { (season, episodes) -> season to episodes.sumOf { it.storage?.total ?: 0 } },
            )
        }
    }
}

/** The languages of [tracks] in their order, each once, with whether any version of it has surround sound or Atmos. */
fun soundByLanguage(tracks: List<Track>): Map<String, SurroundSound?> = tracks.groupBy { it.language }
    .mapValues { (_, versions) ->
        versions.filter { it.group == Track.SURROUND }.map { SurroundSound(it.channels ?: 0, it.atmos) }
            .maxWithOrNull(compareBy<SurroundSound>({ it.atmos }, { it.channels }))
    }
