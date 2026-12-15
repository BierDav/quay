package quay.ui.i18n

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

// Schmäh's Kotlin SDK (0.1.1) ships no wasmJs variant, so the browser renders the English strings compiled into
// the app until it does; catalog text and API requests still follow the chosen language. Reimplementing the
// delivery protocol here would fork its verification and fallback rules, so Quay waits for the SDK instead.

@Composable
internal actual fun ProvideTranslations(uiTag: String, content: @Composable () -> Unit) = content()

@Composable
actual fun quayString(resource: StringResource, vararg args: Any): String = stringResource(resource, *args)
