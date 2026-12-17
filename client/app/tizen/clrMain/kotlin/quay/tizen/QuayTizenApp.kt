package quay.tizen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import quay.ui.i18n.InMemoryLanguageStore
import quay.ui.i18n.LanguageSettings
import quay.ui.i18n.LocalizedQuayTheme
import quay.ui.shared.screens.SharedLoadingScreen

/**
 * The root the Tizen host composes into its window. First milestone: Quay's theme and loading screen under TV mode.
 * Next (docs/tizen-dotnet.md#next-steps): a TizenAuth like WebAuth (pairing sign-in from a phone), a platform bridge
 * like WebPlatformBridge, and QuayApp with TvWindowInsets.
 */
@Composable
fun QuayTizenApp(tizen: QuayTizenRemote) {
    // TODO(quay-integration): keep the choice in Tizen's Preference store instead of memory.
    val languageSettings = remember { LanguageSettings(InMemoryLanguageStore()) }
    LocalizedQuayTheme(languageSettings) {
        TvHost(tizen) {
            SharedLoadingScreen()
        }
    }
}
