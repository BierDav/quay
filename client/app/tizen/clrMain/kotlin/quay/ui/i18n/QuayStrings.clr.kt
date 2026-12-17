package quay.ui.i18n

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

// Schmäh's Kotlin SDK has no CLR variant, so the TV renders the strings bundled as Compose resources, as the
// browser does; catalog text and API requests still follow the chosen language.

@Composable
internal actual fun ProvideTranslations(uiTag: String, content: @Composable () -> Unit) = content()

@Composable
actual fun quayString(resource: StringResource, vararg args: Any): String = stringResource(resource, *args)
