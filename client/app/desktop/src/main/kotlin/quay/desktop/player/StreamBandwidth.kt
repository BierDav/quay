package quay.desktop.player

import quay.data.download.SURROUND_BANDWIDTH
import quay.desktop.MacNative
import quay.desktop.pip.MacPip
import java.util.prefs.Preferences

/**
 * How fast videos stream to this Mac, for whether the next one is opened with surround sound: AVPlayer keeps the sound
 * it opened a stream with. The last measurement (`StreamBandwidth.m`) is kept in the app's preferences, so a Mac on a
 * slow connection does not start with a video that takes long to open.
 */
internal object StreamBandwidth {
    private val prefs get() = Preferences.userRoot().node("io/github/bierdav/quay/desktop/player")

    /** Whether the connection does for surround sound; so it does until it was measured. */
    fun allowsSurround(measured: Double = measured()): Boolean {
        if (measured > 0) runCatching { prefs.putDouble(KEY_BANDWIDTH, measured) }
        val known = if (measured > 0) measured else prefs.getDouble(KEY_BANDWIDTH, 0.0)
        return known <= 0 || known >= SURROUND_BANDWIDTH
    }

    private fun measured(): Double = if (MacNative.loaded) MacPip.streamBandwidth() else 0.0

    private const val KEY_BANDWIDTH = "streamBandwidth"
}
