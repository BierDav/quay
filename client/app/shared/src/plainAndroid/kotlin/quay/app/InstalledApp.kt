package quay.app

import android.content.Context
import androidx.compose.runtime.Composable

/** Development builds run the checkout. */
internal fun startUpdates(context: Context, version: String) = QuayUpdates.start(context.noBackupFilesDir.path, version)

/** What only installed releases have around their screens. */
@Composable
internal fun InstalledApp(inUse: Boolean, content: @Composable () -> Unit) = content()
