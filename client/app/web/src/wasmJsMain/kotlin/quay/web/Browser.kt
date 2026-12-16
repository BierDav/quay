@file:OptIn(ExperimentalWasmJsInterop::class)

package quay.web

import kotlinx.coroutines.await
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.js

// Small typed wrappers over the browser APIs the web app needs.

internal fun pageOrigin(): String = js("window.location.origin")

internal fun queryParameter(name: String): String? = js("new URLSearchParams(window.location.search).get(name)")

/** Drops the sign-in query (`?code=…`) from the address bar without reloading. */
internal fun clearQuery(): Unit = js("window.history.replaceState(null, '', window.location.pathname)")

internal fun pagePath(): String = js("window.location.pathname")

/** Changes the address bar to [path], keeping the fragment, without reloading. */
internal fun replaceAddress(path: String): Unit =
    js("window.history.replaceState(null, '', path + window.location.hash)")

internal fun navigateTo(url: String): Unit = js("window.location.assign(url)")

internal fun openInNewTab(url: String): Unit = js("{ window.open(url, '_blank', 'noopener'); }")

internal fun localGet(key: String): String? = js("window.localStorage.getItem(key)")

internal fun localSet(key: String, value: String): Unit = js("window.localStorage.setItem(key, value)")

internal fun localRemove(key: String): Unit = js("window.localStorage.removeItem(key)")

internal fun sessionGet(key: String): String? = js("window.sessionStorage.getItem(key)")

internal fun sessionSet(key: String, value: String): Unit = js("window.sessionStorage.setItem(key, value)")

internal fun sessionRemove(key: String): Unit = js("window.sessionStorage.removeItem(key)")

internal fun encodeUriComponent(value: String): String = js("encodeURIComponent(value)")

/** A 43-character base64url PKCE code verifier from 32 random bytes. */
internal fun randomVerifier(): String = js(
    """(() => {
        const bytes = new Uint8Array(32);
        crypto.getRandomValues(bytes);
        return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    })()""",
)

private fun sha256Base64Url(value: String): Promise<JsString> = js(
    """crypto.subtle.digest('SHA-256', new TextEncoder().encode(value)).then((digest) =>
        btoa(String.fromCharCode(...new Uint8Array(digest)))
            .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''))""",
)

/** The S256 PKCE challenge for [verifier]. */
internal suspend fun pkceChallenge(verifier: String): String = sha256Base64Url(verifier).await<JsString>().toString()
