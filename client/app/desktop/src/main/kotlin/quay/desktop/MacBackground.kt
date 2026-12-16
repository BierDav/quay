package quay.desktop

import kotlinx.coroutines.delay

/**
 * Keeps downloads going when Quay is not in front (see src/main/macos/BackgroundDownloads.m): no App Nap while
 * [DesktopDownloads] runs, and closing the window then hides Quay until they finish instead of quitting.
 */
internal object MacBackground {
    private const val HIDDEN_CHECK_MS = 1_000L

    /** Holds off App Nap while [downloading]; macOS would otherwise slow a hidden Quay's downloads to a crawl. */
    fun setDownloading(downloading: Boolean) {
        if (!MacNative.loaded) return
        if (downloading) beginDownloading() else endDownloading()
    }

    /**
     * Closes Quay's window the way a running download needs: hides the app while [DesktopDownloads] runs and
     * returns true once they finish with Quay still hidden, or false as soon as Quay is shown again (a Dock click),
     * which cancels quitting. Without downloads it returns true at once.
     */
    suspend fun hideUntilDownloadsFinish(): Boolean {
        if (!DesktopDownloads.running.value || !MacNative.loaded) return true
        hideApp()
        delay(HIDDEN_CHECK_MS) // NSApp hides asynchronously
        while (DesktopDownloads.running.value) {
            if (!isAppHidden()) return false
            delay(HIDDEN_CHECK_MS)
        }
        return isAppHidden()
    }

    private external fun beginDownloading()

    private external fun endDownloading()

    private external fun hideApp()

    private external fun isAppHidden(): Boolean
}
