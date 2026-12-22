package quay.api

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.encodedPath
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import quay.api.generated.apis.AuthApi
import quay.api.generated.apis.CatalogApi
import quay.api.generated.apis.ConnectApi
import quay.api.generated.apis.HomeApi
import quay.api.generated.apis.ProgressApi
import quay.api.generated.apis.SyncApi
import quay.api.generated.apis.SystemApi
import quay.api.generated.apis.VideosApi

/**
 * RFC 9457 Problem Details payload emitted by Quay's Huma v2 server.
 */
@Serializable
data class ProblemDetails(
    val type: String? = null,
    val title: String? = null,
    val status: Int? = null,
    val detail: String? = null,
)

/**
 * Provides the active bearer token for authenticated requests, or null when signed out.
 */
fun interface TokenProvider {
    fun currentToken(): String?
}

/**
 * Thin facade around the OpenAPI-generated KMP Ktor SDK.
 * All DTOs and HTTP operations are generated from `api/openapi.yaml`; this wrapper only
 * configures the shared Ktor engine, timeouts, JSON codec, base URL, and scoped bearer auth.
 */
class QuayApiClient(baseUrl: String, private val tokenProvider: TokenProvider, engine: HttpClientEngine? = null) {
    internal val connectToken: String? get() = tokenProvider.currentToken()
    private val normalizedBaseUrl = baseUrl.trimEnd('/')
    private val basePathPrefix = Url(normalizedBaseUrl).encodedPath.trimEnd('/')

    private val bearerAuthPlugin = createClientPlugin("QuayBearerAuth") {
        onRequest { request, _ ->
            val relativePath = normalizeRelativePath(request.url.encodedPath, basePathPrefix)
            if (isPublicPath(relativePath) || relativePath == CONNECT_SOCKET_PATH) return@onRequest
            if (request.headers.contains(HttpHeaders.Authorization)) return@onRequest
            tokenProvider.currentToken()?.takeIf { it.isNotBlank() }?.let { token ->
                request.header(HttpHeaders.Authorization, "Bearer $token")
            }
        }
    }

    private val httpClientConfig: (HttpClientConfig<*>) -> Unit = { config ->
        config.followRedirects = false
        config.install(ContentNegotiation) {
            json(QuayJson)
        }
        config.install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
            socketTimeoutMillis = SOCKET_TIMEOUT_MS
        }
        config.install(WebSockets)
        config.install(bearerAuthPlugin)
    }

    val httpClient: HttpClient = if (engine != null) {
        HttpClient(engine, httpClientConfig)
    } else {
        HttpClient(httpClientConfig)
    }

    val system: SystemApi = SystemApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val auth: AuthApi = AuthApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val catalog: CatalogApi = CatalogApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val home: HomeApi = HomeApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val progress: ProgressApi = ProgressApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val sync: SyncApi = SyncApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val videos: VideosApi = VideosApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)
    val connect: ConnectApi = ConnectApi(baseUrl = normalizedBaseUrl, httpClient = httpClient)

    /** The server's base URL without a trailing slash, for requests the generated SDK does not cover. */
    val baseUrl: String get() = normalizedBaseUrl

    fun close() {
        httpClient.close()
    }

    companion object {
        internal const val CONNECT_SOCKET_PATH = "/v1/connect/socket"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val SOCKET_TIMEOUT_MS = 30_000L

        private val PUBLIC_EXACT_PATHS = setOf(
            "/livez",
            "/readyz",
            "/pair",
            "/v1/auth/pairings",
            "/v1/auth/token",
            "/v1/client-config",
        )

        private val PUBLIC_PATH_PREFIXES = listOf(
            "/.well-known/",
            "/auth/",
            "/stream/",
        )

        val QuayJson: Json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            isLenient = false
        }

        fun parseProblemDetails(body: String): ProblemDetails? = runCatching {
            QuayJson.decodeFromString(ProblemDetails.serializer(), body)
        }.getOrNull()

        internal fun normalizeRelativePath(encodedPath: String, basePathPrefix: String): String {
            val stripped = if (basePathPrefix.isNotEmpty() && encodedPath.startsWith(basePathPrefix)) {
                encodedPath.removePrefix(basePathPrefix)
            } else {
                encodedPath
            }
            return if (stripped.startsWith('/')) stripped else "/$stripped"
        }

        internal fun isPublicPath(path: String): Boolean =
            path in PUBLIC_EXACT_PATHS || PUBLIC_PATH_PREFIXES.any { path.startsWith(it) }
    }
}
