package quay.telemetry

/** A stream's link carries its token as a path segment: whoever has it can watch the video. */
private val STREAM_TOKEN = Regex("""(/stream/)[^/\s"'\]]+""")

/** Sign-in codes and tokens in a query. */
private val SECRET_PARAMETER =
    Regex("""([?&](?:code|code_verifier|code_challenge|state|token|access_token|signature|sig)=)[^&#\s"'\]]+""")

/** [text] without the secrets of any URL in it; exception messages often quote the URL that failed. */
fun redacted(text: String): String =
    text.replace(STREAM_TOKEN, "$1[redacted]").replace(SECRET_PARAMETER, "$1[redacted]")
