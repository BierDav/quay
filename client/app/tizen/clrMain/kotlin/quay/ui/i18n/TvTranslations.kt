package quay.ui.i18n

import System.IO.Directory
import System.IO.File
import System.IO.Path
import io.github.bierdav.schmaeh.Catalog
import io.github.bierdav.schmaeh.SchmaehClient
import io.github.bierdav.schmaeh.SchmaehConfig
import io.github.bierdav.schmaeh.SchmaehStorage
import io.github.bierdav.schmaeh.Translations
import io.github.bierdav.schmaeh.digestOf
import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.createClientPlugin
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import quay.tizen.auth.replacePrivately
import quay.ui.i18n.generated.SchmaehCatalog

/**
 * Schmäh's published translations of Quay's texts, one for the process. What the TV has kept shows at once and without the server,
 * which is asked afterwards: Schmäh's own SchmaehProvider asks first and waits up to four seconds for an answer, so each start would
 * begin in English. Nothing here runs on the thread that draws.
 *
 * @param directory where the TV keeps them
 * @param baseUrl another server than the build's, for the tests
 * @param checkEvery how old they get before the server is asked again. The other apps ask every minute; a TV that is on all evening
 * need not.
 * @param retryEvery how soon a server that didn't answer is asked again
 */
class TvTranslations(
    directory: String,
    scope: CoroutineScope,
    baseUrl: String = SchmaehCatalog.BASE_URL,
    checkEvery: Duration = 15.minutes,
    private val retryEvery: Duration = 1.minutes,
) {
    private val wanted = MutableStateFlow<String?>(null)
    private val current = MutableStateFlow<Translations?>(null)

    /** Those of the language that shows; null until they are read, and the built-in English applies. */
    val translations: StateFlow<Translations?> = current.asStateFlow()

    @Volatile
    private var ask = true

    init {
        scope.launch(Dispatchers.Default) {
            // Reads the catalogue and computes its digest, which takes a TV a moment.
            val client = client(directory, baseUrl, checkEvery)
            wanted.collectLatest { tag -> if (tag != null) follow(client, tag) }
        }
    }

    /** Shows [language], a BCP 47 tag, from now on. */
    fun show(language: String) {
        wanted.value = language
    }

    private suspend fun follow(client: SchmaehClient, language: String) {
        ask = false
        client.setLocale(language)
        ask = true
        current.value = client.translations.value
        while (true) {
            client.refresh() // Only asks when it is time to.
            current.value = client.translations.value
            delay(retryEvery)
        }
    }

    private fun client(directory: String, baseUrl: String, checkEvery: Duration): SchmaehClient {
        val catalog = Catalog.parse(SchmaehCatalog.JSON)
        val config = SchmaehConfig(baseUrl, SchmaehCatalog.PROJECT, SchmaehCatalog.CHANNEL, catalog, revalidateAfter = checkEvery)
        val http = HttpClient {
            // The name, although it isn't used: DotKt mixes up the parameters of a suspend lambda that has two of `_`.
            install(createClientPlugin("KeptFirst") { onRequest { request, _ -> check(ask) { "The kept translations first" } } })
        }
        return SchmaehClient(config, http, FileTranslationStore(directory, catalog.digest))
    }
}

/** Files in [directory] that belong to the build's catalogue, whose [digest] they are kept under. Those of older builds go. */
private class FileTranslationStore(directory: String, digest: String) : SchmaehStorage {
    private val files = Path.Combine(directory, digest)

    init {
        try {
            Directory.CreateDirectory(files)
            for (other in Directory.GetDirectories(directory)) if (other != files) Directory.Delete(other, true)
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            // Then nothing is kept, or something old takes up space.
        }
    }

    private fun file(key: String) = Path.Combine(files, digestOf(JsonPrimitive(key)) + ".json")

    override suspend fun read(key: String): String? = file(key).let { if (File.Exists(it)) File.ReadAllText(it) else null }

    override suspend fun write(key: String, value: String) = replacePrivately(file(key), value)

    override suspend fun remove(key: String) = File.Delete(file(key))
}

/** Keeps the language chosen on this TV in [directory]. [scope] writes it: the thread that draws must not wait for the disk. */
class FileLanguageStore(directory: String, private val scope: CoroutineScope) : LanguagePreferenceStore {
    private val file = Path.Combine(directory, "language.txt")
    private val chosen = MutableStateFlow<String?>(null)
    private var writes = false

    override fun load(): String? = try {
        (if (File.Exists(file)) File.ReadAllText(file).trim() else "").ifEmpty { null }
    } catch (
        @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
    ) {
        null // The TV's own language, then.
    }

    override fun save(tag: String?) {
        chosen.value = tag
        if (writes) return
        writes = true
        // One after the other, and always the latest.
        scope.launch(Dispatchers.Default) { chosen.collect { replacePrivately(file, it.orEmpty()) } }
    }
}
