package quay.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.bierdav.schmaeh.Translations
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import quay.ui.i18n.generated.SchmaehCatalog

/** The process's translations; without them, as on the page after an error, all is in the built-in English. */
internal val LocalTvTranslations = staticCompositionLocalOf<TvTranslations?> { null }

private val LocalTranslations = staticCompositionLocalOf<Translations?> { null }

@Composable
internal actual fun ProvideTranslations(uiTag: String, content: @Composable () -> Unit) {
    val all = LocalTvTranslations.current
    if (all == null) {
        content()
        return
    }
    remember(all, uiTag) { all.show(uiTag) }
    val translations by all.translations.collectAsState()
    CompositionLocalProvider(LocalTranslations provides translations, content = content)
}

@Composable
actual fun quayString(resource: StringResource, vararg args: Any): String {
    val translations = LocalTranslations.current
    // Schmäh checks each translation against its source, which costs more than remembering it.
    val translated = remember(translations, resource, *args) {
        // Arguments are arg1, arg2, … in the catalogue, as Schmäh's Gradle plugin names them.
        val named = args.withIndex().associate { (index, value) -> "arg${index + 1}" to value as Any? }
        translations?.formatOrNull(SchmaehCatalog.KEY_PREFIX + resource.key, named)
    }
    return translated ?: stringResource(resource, *args)
}
