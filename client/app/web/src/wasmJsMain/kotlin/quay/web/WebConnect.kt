@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.ui.shared.connect.ConnectDeviceStore
import quay.ui.shared.connect.connectDeviceName
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

/**
 * This page as a Quay Connect device. Each tab plays on its own, so each page gets an ID of its own. Not kept in
 * session storage: a duplicated tab copies that, and the two tabs would keep pushing each other offline. A reload
 * loses nothing by it, since the server forgets a device's playback with its stream anyway. In TV mode ([tv]) it is a
 * TV, named as the phone that signs it in calls it.
 */
internal fun webConnectIdentity(tv: Boolean): ConnectIdentity = if (tv) {
    ConnectIdentity("web-" + randomDeviceId(), connectDeviceName(tvDeviceName()), ConnectDevice.Kind.TV)
} else {
    ConnectIdentity("web-" + randomDeviceId(), connectDeviceName(browserDeviceName()), ConnectDevice.Kind.WEB)
}

/**
 * The device [profile] last watched on in this browser, in `localStorage`: unlike the tab's own ID it is the browser's
 * choice, shared by its tabs and kept across visits. Each profile has its own.
 */
internal class WebWatchOn(private val profile: String) : ConnectDeviceStore {
    override fun load(): String? = runCatching { storageGet("$KEY_WATCH_ON.$profile") }.getOrNull()

    override fun save(deviceId: String) {
        runCatching { storageSet("$KEY_WATCH_ON.$profile", deviceId) }
    }
}

private const val KEY_WATCH_ON = "quay.connect.watchOn"

private fun storageGet(key: String): String? = js("window.localStorage.getItem(key)")

private fun storageSet(key: String, value: String): Unit = js("window.localStorage.setItem(key, value)")

/** "Chrome on Mac", "Safari on iPhone" and the like, from the user agent. */
private fun browserDeviceName(): String {
    val agent = userAgent()
    val system = systemName(agent)
    return if (system == null) browserName(agent) else "${browserName(agent)} on $system"
}

private fun browserName(agent: String): String = when {
    "Edg/" in agent -> "Edge"
    "Firefox/" in agent -> "Firefox"
    "Chrome/" in agent || "CriOS/" in agent -> "Chrome"
    "Safari/" in agent -> "Safari"
    else -> "Browser"
}

private fun systemName(agent: String): String? = when {
    "iPhone" in agent -> "iPhone"
    "iPad" in agent -> "iPad"
    "Android" in agent -> "Android"
    "Mac OS X" in agent || "Macintosh" in agent -> "Mac"
    "Windows" in agent -> "Windows"
    "Linux" in agent -> "Linux"
    else -> null
}

private fun userAgent(): String = js("navigator.userAgent")

private fun randomDeviceId(): String = js("crypto.randomUUID()")
