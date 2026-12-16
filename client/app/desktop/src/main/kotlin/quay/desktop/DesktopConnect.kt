package quay.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import quay.api.connect.ConnectIdentity
import quay.api.generated.models.ConnectDevice
import quay.desktop.pip.MacAirPlayTargets
import quay.ui.player.ConnectPlayerReceiver
import quay.ui.shared.connect.ApiConnectServer
import quay.ui.shared.connect.ConnectDeviceStore
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.QuayConnect
import quay.ui.shared.connect.connectDeviceName
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.prefs.Preferences

/** The Mac's Quay Connect: online while signed in, its commands carried out by the shared player. */
internal class DesktopConnect(val connect: QuayConnect, val receiver: ConnectPlayerReceiver) {
    val host = ConnectHost(connect)

    /** AirPlay, for the Connect bar and the player's Connect card alike. */
    val cast = MacAirPlayTargets()
}

@Composable
internal fun rememberDesktopConnect(platform: DesktopPlatformBridge, scope: CoroutineScope): DesktopConnect {
    val connect = remember(platform) {
        val receiver = ConnectPlayerReceiver(open = platform::play)
        val quayConnect = QuayConnect(
            desktopConnectIdentity(),
            ApiConnectServer(platform),
            scope,
            store = DesktopWatchOn,
        )
        DesktopConnect(quayConnect, receiver).also {
            it.connect.receiver = receiver
        }
    }
    DisposableEffect(connect) {
        connect.connect.start()
        onDispose { connect.connect.stop() }
    }
    return connect
}

/** This Mac as a Connect device: an ID kept in the app's preferences, named after the computer. */
private fun desktopConnectIdentity(): ConnectIdentity {
    val prefs = Preferences.userRoot().node(CONNECT_NODE)
    val id = prefs.get(KEY_DEVICE, null) ?: "mac-${UUID.randomUUID()}".also {
        prefs.put(KEY_DEVICE, it)
        runCatching { prefs.flush() }
    }
    return ConnectIdentity(id, connectDeviceName(computerName() ?: "Mac"), ConnectDevice.Kind.DESKTOP)
}

/** The device this Mac last watched on, kept beside its Connect ID. */
private object DesktopWatchOn : ConnectDeviceStore {
    private val prefs get() = Preferences.userRoot().node(CONNECT_NODE)

    override fun load(): String? = prefs.get(KEY_WATCH_ON, null)

    override fun save(deviceId: String) {
        prefs.put(KEY_WATCH_ON, deviceId)
        runCatching { prefs.flush() }
    }
}

/** The name macOS shows for this computer ("David's MacBook Pro"), or null if it can't be read. */
private fun computerName(): String? = runCatching {
    val process = ProcessBuilder("/usr/sbin/scutil", "--get", "ComputerName").redirectErrorStream(true).start()
    if (!process.waitFor(2, TimeUnit.SECONDS)) {
        process.destroy()
        return null
    }
    process.inputStream.bufferedReader().readText().trim().takeIf { process.exitValue() == 0 && it.isNotEmpty() }
}.getOrNull()

private const val CONNECT_NODE = "io/github/bierdav/quay/desktop/connect"
private const val KEY_DEVICE = "deviceId"
private const val KEY_WATCH_ON = "watchOn"
