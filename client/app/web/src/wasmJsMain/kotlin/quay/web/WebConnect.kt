@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.ui.shared.connect.connectDeviceName
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

/**
 * This tab as a Quay Connect device. Each tab plays on its own, so each is its own device: the ID lives in the
 * tab's session storage, which survives reloads but not a new tab.
 */
internal fun webConnectIdentity(): ConnectIdentity {
    val id = sessionGet(KEY_DEVICE) ?: ("web-" + randomDeviceId()).also { sessionSet(KEY_DEVICE, it) }
    return ConnectIdentity(id, connectDeviceName(browserDeviceName()), ConnectDevice.Kind.WEB)
}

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

private const val KEY_DEVICE = "quay.connect.device"
