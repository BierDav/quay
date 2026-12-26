package quay.ui.shared

import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import kotlinx.coroutines.delay
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** Only the native release builds include this file and the matching Overdub host. */
object QuayUpdates {
    private const val PUBLIC_KEY =
        "BKc5++ThCUnTE22FDBmpt/YWrkUXk6J7+tlltYnSvMjMDD7F2Q9aANP6xbJXxuaGBQokpQpgFkA2gu83uT39Bn4="
    private const val SITE = "https://raw.githubusercontent.com/BierDav/quay/overdub"

    fun start(directory: String, withUi: Boolean = true) {
        Updates.start(directory, PUBLIC_KEY, OverdubApp, withUi)
        thread(name = "Quay updates", isDaemon = true) { Updates.download(SITE) }
    }

    /** Android also starts for background downloads. Only a start with a UI counts towards rollback. */
    suspend fun opened() {
        Updates.opened()
        delay(5.seconds)
        Updates.worked()
    }
}
