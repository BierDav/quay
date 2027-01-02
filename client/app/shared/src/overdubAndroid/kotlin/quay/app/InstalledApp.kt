package quay.app

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import at.quickme.overdub.android.OverdubTrackDialog
import at.quickme.overdub.android.OverdubTrackList
import at.quickme.overdub.android.OverdubUpdateDialog
import at.quickme.overdub.android.Tracks
import at.quickme.overdub.android.rememberApkUpdates
import at.quickme.overdub.android.rememberTracks
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev
import at.quickme.overdub.ui.LocalOpenOverdubControls
import at.quickme.overdub.ui.OverdubDevFrame
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.updates_builds
import quay.ui.resources.updates_controls

/** Whether Overdub's controls are around the app: from the first look at them until the process ends. */
private object DevControls {
    var shown by mutableStateOf(false)
        private set
    var opening by mutableStateOf(false)

    fun open() {
        shown = true
        opening = true
    }
}

/** Whether the build has the server's key for branches (app/android/build.gradle.kts), without which Overdub refuses. */
private val Context.updatesItself: Boolean
    get() {
        val info = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
        return info.metaData?.getString("at.quickme.overdub.apk.trackKey").orEmpty().removePrefix("value:").isNotEmpty()
    }

/** Starts the updates of the build that is installed: that of main, or of a branch somebody picked. */
internal fun startUpdates(context: Context, version: String) {
    val directory = context.noBackupFilesDir.path
    val updates = if (context.updatesItself) Tracks.get(context)?.updates(OverdubApp, directory) else null
    QuayUpdates.start(directory, version, withUi = false, tools = { DevSettings() }) {
        if (updates == null) {
            OverdubApp.start(directory)
        } else {
            OverdubApp.start(updates.directory, updates.publicKeys, updates.server)
        }
    }
}

/**
 * What only installed releases have around their screens: they offer newer releases, show live previews, and have
 * Overdub's controls once Settings opened them. No release is installed over what plays ([inUse]).
 */
@Composable
internal fun InstalledApp(inUse: Boolean, content: @Composable () -> Unit) {
    val current by rememberUpdatedState(content)
    // The app keeps its state as the controls come.
    val app = remember { movableContentOf { current() } }
    val updatesItself = LocalContext.current.updatesItself
    val updates = if (updatesItself) rememberApkUpdates(safeToInstall = !inUse) else null
    val tracks = if (updatesItself) rememberTracks() else null
    val preview = tracks?.state?.collectAsState()?.value?.devServer
    when {
        preview != null -> OverdubDev(OverdubApp, server = preview) { app() }

        DevControls.shown -> OverdubDevFrame(OverdubApp, darkTheme = true) {
            val open = LocalOpenOverdubControls.current
            LaunchedEffect(DevControls.opening) {
                if (DevControls.opening) {
                    DevControls.opening = false
                    open?.invoke()
                }
            }
            app()
        }

        else -> app()
    }
    if (updates != null && !inUse) OverdubUpdateDialog(updates)
    if (tracks != null) OverdubTrackDialog(tracks)
}

/** In Settings, below the version: opens Overdub's controls, and lists the builds of branches to try. */
@Composable
private fun DevSettings() {
    val tracks = if (LocalContext.current.updatesItself) rememberTracks() else null
    var builds by remember { mutableStateOf(false) }
    Column {
        TextButton(onClick = DevControls::open) { Text(quayString(Res.string.updates_controls)) }
        if (tracks != null) {
            TextButton(onClick = { builds = !builds }) { Text(quayString(Res.string.updates_builds)) }
            if (builds) OverdubTrackList(tracks)
        }
    }
}
