package quay.tizen

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.FontLoadResult
import androidx.compose.ui.text.platform.Typeface
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import quay.ui.shared.tv.RemoteMediaKey
import quay.ui.shared.tv.TV_WIDTH_DP
import quay.ui.shared.tv.TvRemote
import quay.ui.shared.tv.TvRemoteScope
import quay.ui.theme.rememberGoogleSansFontFamily

/*
 * TV mode for the Tizen .NET app, mirroring client/app/web/.../TvWeb.kt: the C# host (BierDav/dotktx.compose.tizen)
 * owns the window, the GL surface and the remote, and hands Quay the keys Compose has no key events for. Back goes
 * to TvRemote.back(), which TvRemoteScope turns into a NavigationEventInput back event (closing the player, a page,
 * then Home) and calls onExit at the root; the D-pad and OK arrive as ordinary Compose key events.
 */

/**
 * The TV's safe area: content keeps this far from the screen's edges, which some TVs still crop. In pixels it is the
 * browser app's (48 and 32 at 1080p), whose pages have fewer dp: a TV crops as much whatever [TV_WIDTH_DP] is.
 */
internal val TvWindowInsets = WindowInsets(left = 32.dp, top = 21.dp, right = 32.dp, bottom = 21.dp)

/**
 * What the C# host calls. It forwards every Tizen key-down (EFL key name, e.g. `XF86Back`) to [onKey] before Compose
 * sees it, and stops forwarding the key when [onKey] took it.
 */
class QuayTizenRemote(
    /** Leaves the app (`Tizen.Applications.Application.Current.Exit()` in the host). */
    private val exitApp: () -> Unit,
    /** Opens a URL in the TV's own browser (`Tizen.Applications.AppControl` with the browser's operation). */
    private val openInBrowser: (String) -> Unit,
) {
    val remote: TvRemote = TvRemote()

    /** True when Quay took [keyName]. */
    fun onKey(keyName: String): Boolean {
        if (keyName in BACK_KEYS) {
            remote.back()
            return true
        }
        val media = MEDIA_KEYS[keyName] ?: return false
        remote.press(media)
        return true
    }

    internal fun exit() = exitApp()

    internal val uriHandler: UriHandler = object : UriHandler {
        override fun openUri(uri: String) = openInBrowser(uri)
    }

    companion object {
        /** Samsung's Back (Tizen key code 10009) and Escape, so a keyboard on the emulator tries it too. */
        val BACK_KEYS = setOf("XF86Back", "Escape")

        /**
         * The media keys the host registers with Tizen's input device API (`TVInputDevice`/`InputDevice`) so they
         * reach the app at all.
         */
        val MEDIA_KEYS = mapOf(
            "XF86AudioPlay" to RemoteMediaKey.PLAY,
            "XF86AudioPause" to RemoteMediaKey.PAUSE,
            "XF86PlayBack" to RemoteMediaKey.PLAY_PAUSE,
            "XF86AudioStop" to RemoteMediaKey.STOP,
            "XF86AudioRewind" to RemoteMediaKey.REWIND,
            "XF86AudioForward" to RemoteMediaKey.FAST_FORWARD,
        )
    }
}

/**
 * The names Compose looks for last when a text asks for sans-serif, serif, monospace or cursive, or for no font at all, as the
 * player's subtitles do (GenericFontFamiliesMapping in its PlatformFont.nonAndroid.kt).
 */
private val LAST_CHOICES = listOf("Arial", "Times New Roman", "Consolas", "Comic Sans MS")

/**
 * Gives Quay's own font those names, for the whole window. Without it, a text that names no font ends the app on a system where
 * Compose finds none ("Could not load font").
 */
@Composable
private fun FallbackFont() {
    val resolver = LocalFontFamilyResolver.current
    val quays = rememberGoogleSansFontFamily()
    remember(resolver, quays) {
        val font = (resolver.resolve(quays, FontWeight.Normal).value as FontLoadResult).typeface
        // Resolving a typeface is what makes its name known.
        if (font != null) for (name in LAST_CHOICES) resolver.resolve(FontFamily(Typeface(font, name)))
        LAST_CHOICES
    }
}

/** How wide Android TV lays its pages out, whatever the screen's pixels. */
internal const val ANDROID_TV_WIDTH_DP = 960f

/**
 * [content] as the TV shows it: [TvRemoteScope] for the remote (LocalTvMode, focus root, Back), laid out [widthDp]
 * wide. Back at the app's root leaves the app, and links open in the TV's browser.
 */
@Composable
fun TvHost(tizen: QuayTizenRemote, widthDp: Float = TV_WIDTH_DP, content: @Composable () -> Unit) {
    FallbackFont()
    val width = LocalWindowInfo.current.containerSize.width
    val fontScale = LocalDensity.current.fontScale
    val density = remember(width, fontScale, widthDp) { Density(width.coerceAtLeast(1) / widthDp, fontScale) }
    CompositionLocalProvider(LocalDensity provides density, LocalUriHandler provides tizen.uriHandler) {
        TvRemoteScope(tizen.remote, onExit = tizen::exit) { content() }
    }
}
