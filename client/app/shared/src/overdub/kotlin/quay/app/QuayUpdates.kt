package quay.app

import androidx.compose.runtime.Composable
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import kotlinx.coroutines.delay
import quay.ui.shared.UpdateVersions
import quay.ui.shared.VersionSettings
import quay.ui.shared.screens.versionSettings
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** Only builds for Overdub include this file and the matching host. */
object QuayUpdates {
    // Lists every update of the last releases, for the picker. The newest one comes from the server in the build file.
    private const val PICKER = "https://raw.githubusercontent.com/BierDav/quay/overdub"
    private lateinit var versions: UpdateVersions

    /** [startNewest] installs the newest update, unless the picker holds on to a version. */
    fun start(
        directory: String,
        version: String,
        withUi: Boolean = true,
        tools: @Composable () -> Unit = {},
        startNewest: () -> Unit = { OverdubApp.start(directory) },
    ) {
        versions = UpdateVersions(File(directory), version, OverdubApp, OverdubApp.publicKeys, PICKER)
        versions.start(withUi)
        if (versions.initial == null) startNewest()
        versionSettings = {
            VersionSettings(versions, versions.running)
            tools()
        }
    }

    /** Android also starts for background downloads. Only a start with a UI counts towards rollback. */
    suspend fun opened() {
        Updates.uiStarted()
        versions.opened()
        delay(5.seconds)
        Updates.confirm()
        versions.worked()
    }
}
