package quay.ui.player

import kotlinx.coroutines.CoroutineScope
import quay.api.connect.ConnectIdentity
import quay.ui.shared.QuayPlatformBridge
import quay.ui.shared.connect.ApiConnectServer
import quay.ui.shared.connect.ConnectDeviceStore
import quay.ui.shared.connect.ConnectHost
import quay.ui.shared.connect.InMemoryConnectDeviceStore
import quay.ui.shared.connect.QuayConnect

/** One signed-in profile's connection and player. The host controls when the device is online. */
class PlayerConnect(
    platform: QuayPlatformBridge,
    identity: ConnectIdentity,
    scope: CoroutineScope,
    alwaysPlayHere: Boolean = false,
    store: ConnectDeviceStore = InMemoryConnectDeviceStore(),
) {
    val receiver = ConnectPlayerReceiver(open = platform::play)
    val connect =
        QuayConnect(identity, ApiConnectServer(platform), scope, alwaysPlayHere = alwaysPlayHere, store = store)
    val host = ConnectHost(connect)

    init {
        connect.receiver = receiver
    }
}
