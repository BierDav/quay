package quay.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.bierdav.schmaeh.Catalog
import io.github.bierdav.schmaeh.SchmaehClient
import io.github.bierdav.schmaeh.SchmaehConfig
import io.github.bierdav.schmaeh.compose.SchmaehProvider
import io.github.bierdav.schmaeh.compose.schmaehString
import io.github.bierdav.schmaeh.defaultStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.jetbrains.compose.resources.StringResource
import quay.ui.i18n.generated.SchmaehCatalog

// Android and desktop share this setup; the browser has no Schmäh SDK yet (see QuayStrings.wasmJs.kt).
private val schmaehScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

private fun schmaehConfig() = SchmaehConfig(
    baseUrl = SchmaehCatalog.BASE_URL,
    project = SchmaehCatalog.PROJECT,
    channel = SchmaehCatalog.CHANNEL,
    catalog = Catalog.parse(SchmaehCatalog.JSON),
)

/** One client per process: it caches bundles under the user's data directory and revalidates every minute. */
private val desktopSchmaeh: SchmaehClient by lazy {
    SchmaehClient(schmaehConfig(), HttpClient(CIO), defaultStorage("quay")).also { it.start(schmaehScope) }
}

@Composable
internal actual fun ProvideTranslations(uiTag: String, content: @Composable () -> Unit) {
    if (SchmaehCatalog.BASE_URL.isBlank()) return content()
    val client = remember { desktopSchmaeh }
    SchmaehProvider(client, locale = uiTag, keyPrefix = SchmaehCatalog.KEY_PREFIX, content = content)
}

@Composable
actual fun quayString(resource: StringResource, vararg args: Any): String = schmaehString(resource, *args)
