package quay.desktop.airplay

import java.io.IOException

/** One AirPlay receiver on the local network, as its _airplay._tcp record describes it. */
data class AirPlayReceiver(
    /** Its TXT `deviceid`, e.g. "02:00:00:10:86:56"; the service name when it has none. */
    val id: String,
    /** Its service instance name, e.g. "bedroom-tv". */
    val name: String,
    /** Its IPv4 address. */
    val host: String,
    /** Its AirPlay port, usually 7000. */
    val port: Int,
    /** Its 64-bit TXT `features` (see [parseFeatures]). */
    val features: Long,
    /** Its TXT `flags`. */
    val flags: Long,
    /** Its TXT `model`, e.g. "Q60DD" or "AppleTV14,1". */
    val model: String?,
) {
    /** Whether it plays video from a URL (feature bit 0 Video, bit 4 HTTP Live Streams or bit 49 Video v2). */
    val playsVideo: Boolean get() = features and (FEATURE_VIDEO or FEATURE_HLS or FEATURE_VIDEO_V2) != 0L

    /**
     * Whether it only plays video as AirPlay video v2 (bit 49 without bit 0), as third-party TVs do: it has no /play
     * and takes a URL into its play queue instead ([AirPlaySession]).
     */
    val queuesVideo: Boolean get() = features and FEATURE_VIDEO_V2 != 0L && features and FEATURE_VIDEO == 0L

    companion object {
        private const val FEATURE_VIDEO = 1L shl 0
        private const val FEATURE_HLS = 1L shl 4
        private const val FEATURE_VIDEO_V2 = 1L shl 49

        /**
         * Reads a TXT `features` value: "0xLOW" or "0xLOW,0xHIGH", each half 32 bits, to `(HIGH shl 32) or LOW`.
         * LOW counts as the low 32 bits however few digits it has ("0x7F8AD0,0x38BCF46" is 0x038BCF46_007F8AD0).
         * Anything unreadable is 0.
         */
        fun parseFeatures(value: String?): Long {
            val parts = value?.split(',')?.map { it.trim() } ?: return 0
            val low = parts.getOrNull(0)?.let(::parseHex) ?: return 0
            val high = parts.getOrNull(1)?.let(::parseHex) ?: 0
            return (high shl 32) or (low and 0xFFFF_FFFFL)
        }

        /** Reads a hexadecimal number with or without its "0x". */
        internal fun parseHex(value: String): Long? =
            value.trim().removePrefix("0x").removePrefix("0X").toULongOrNull(16)?.toLong()
    }
}

/** Keeps each receiver's long-term pairing (an opaque string) between runs. */
interface AirPlayCredentialStore {
    /** The credentials saved for [receiverId], or null. */
    fun load(receiverId: String): String?

    /** Keeps [credentials] for [receiverId], replacing any before. */
    fun save(receiverId: String, credentials: String)

    /** Drops what is kept for [receiverId]. */
    fun forget(receiverId: String)
}

/** The receiver wants the code it shows on screen; pair with [AirPlayPinPairing] first. */
class AirPlayPairingRequired(message: String) : Exception(message)

/** The code given to [AirPlayPinPairing.finish] was not the one the receiver showed. */
class AirPlayWrongPin(message: String) : Exception(message)

/** The receiver reported that it could not play what it was given (its error domain and code are in the message). */
class AirPlayPlaybackError(message: String) : IOException(message)

/** What the receiver plays now. */
data class AirPlayStatus(
    /** Where it is, in seconds from the start. */
    val positionSeconds: Double,
    /** How long the video is, in seconds (for a live stream, what the receiver reports). */
    val durationSeconds: Double,
    /** Whether it is playing (rate above 0) rather than paused or buffering. */
    val playing: Boolean,
)
