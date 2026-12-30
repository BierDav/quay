package quay.ui.i18n

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.bierdav.schmaeh.Catalog
import io.github.bierdav.schmaeh.SchmaehClient
import io.github.bierdav.schmaeh.SchmaehConfig
import io.github.bierdav.schmaeh.compose.SchmaehProvider
import io.github.bierdav.schmaeh.compose.schmaehString
import io.github.bierdav.schmaeh.defaultStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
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

/** One client per process: it caches bundles in the app's files and revalidates every minute. */
private object AndroidSchmaeh {
    @Volatile
    private var client: SchmaehClient? = null

    fun get(context: Context): SchmaehClient = client ?: synchronized(this) {
        client ?: SchmaehClient(schmaehConfig(), HttpClient(OkHttp), defaultStorage(context.applicationContext))
            .also {
                it.start(schmaehScope)
                client = it
            }
    }
}

@Composable
internal actual fun ProvideTranslations(uiTag: String, content: @Composable () -> Unit) {
    if (SchmaehCatalog.BASE_URL.isBlank()) return content()
    val context = LocalContext.current
    val client = remember(context) { AndroidSchmaeh.get(context) }
    SchmaehProvider(client, locale = uiTag, keyPrefix = SchmaehCatalog.KEY_PREFIX, content = content)
}

@Composable
actual fun quayString(resource: StringResource, vararg args: Any): String = schmaehString(resource, *args)
