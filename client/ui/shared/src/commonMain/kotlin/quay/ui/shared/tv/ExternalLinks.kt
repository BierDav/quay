package quay.ui.shared.tv

private val WebAddress = Regex("""^(https?)://([^/?#\\@\s]+)(?:[/?#]|$)""", RegexOption.IGNORE_CASE)

/**
 * The origin of an absolute http or https address, `scheme://host[:port]` in lower case without the scheme's
 * default port; null for anything else (a relative path, `javascript:`, an address with a user name, …).
 */
fun webOrigin(url: String): String? {
    val match = WebAddress.find(url) ?: return null
    val scheme = match.groupValues[1].lowercase()
    val host = match.groupValues[2].lowercase()
    val defaultPort = if (scheme == "https") ":443" else ":80"
    return "$scheme://${host.removeSuffix(defaultPort)}"
}

/**
 * Whether [url] leaves the app served from [appOrigin]: a web address on another origin, which a TV app hands to the
 * TV's own browser (the browser app on a Samsung TV does). The app's own pages, and anything that isn't a web
 * address, stay in the app.
 */
fun leavesApp(url: String, appOrigin: String): Boolean {
    val origin = webOrigin(url) ?: return false
    return origin != webOrigin(appOrigin)
}
