package quay.tizen.auth

import System.IO.File
import System.IO.Path
import System.Uri
import System.UriPartial

/**
 * The address of the Quay server to sign in to, as the Android app keeps it: the one saved in [dataDirectory] (typed on this
 * TV, or last signed in to), else [builtIn], else empty. Each profile's session keeps its own server, so changing the
 * address never sends one to another server.
 */
open class ServerAddress(dataDirectory: String, private val builtIn: String = BUILT_IN_SERVER) {
    private val file = Path.Combine(dataDirectory, "server.txt")

    fun load(): String = (if (File.Exists(file)) File.ReadAllText(file).trim() else "").ifEmpty { builtIn }

    open fun save(server: String) = replacePrivately(file, server)
}

/**
 * [input] as the address of a server, as in `https://quay.example.com`, or null when it isn't one: only HTTPS, and nothing
 * after the host and port.
 */
internal fun httpsOrigin(input: String): String? {
    val uri = runCatching { Uri(input.trim()) }.getOrNull() ?: return null
    val valid = uri.Scheme == "https" && uri.Host.isNotEmpty() && uri.UserInfo.isEmpty() &&
        uri.Query.isEmpty() && uri.Fragment.isEmpty() && uri.AbsolutePath == "/"
    return if (valid) uri.GetLeftPart(UriPartial.Authority) else null
}
