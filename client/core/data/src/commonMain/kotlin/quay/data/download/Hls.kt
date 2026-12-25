package quay.data.download

import quay.data.model.Resolution

/** One media segment of an HLS media playlist, with where it sits on the video's timeline. */
internal data class HlsSegment(val uri: String, val startSeconds: Double, val durationSeconds: Double) {
    val endSeconds: Double get() = startSeconds + durationSeconds
}

/**
 * An HLS media playlist: its init sections (`#EXT-X-MAP`) and its segments in playback order. A playlist that has
 * not [ended] (no `#EXT-X-ENDLIST`) belongs to a package still being made, and lists more segments as they exist.
 */
internal data class HlsMediaPlaylist(
    val initUris: List<String>,
    val segments: List<HlsSegment>,
    val ended: Boolean = true,
)

/** A video variant of a master playlist (`#EXT-X-STREAM-INF`). */
internal data class HlsVariant(
    val uri: String,
    val bandwidth: Long,
    val audioGroup: String?,
    val subtitlesGroup: String?,
    /** The variant's average bits per second over the whole video, if the playlist says. */
    val averageBandwidth: Long? = null,
    /** How sharp its picture is, if the playlist says. */
    val resolution: Resolution? = null,
)

/** An alternative rendition of a master playlist (`#EXT-X-MEDIA`): an audio track or subtitles. */
internal data class HlsRendition(val type: String, val groupId: String?, val uri: String)

/**
 * With surround sound, [variants] has every video playlist twice: with the stereo tracks, and with the surround ones
 * ([Hls.SURROUND_GROUP]).
 */
internal data class HlsMaster(val variants: List<HlsVariant>, val renditions: List<HlsRendition>) {
    /** How many renditions of the picture there are to choose from. */
    val videoRenditions: Int get() = variants.distinctBy { it.uri }.size

    /**
     * What the smaller of Quay's two renditions of the picture takes with any sound a player may pick with it. Null
     * when there is only one rendition.
     */
    val fallbackBandwidth: Long?
        get() = variants.filter { it.uri == "fallback.m3u8" }.maxOfOrNull { it.bandwidth }?.takeIf { it > 0 }
}

/** Reads and rewrites the HLS playlists Quay's server packages (fMP4 segments, audio renditions, WebVTT subtitles). */
internal object Hls {
    /** The group the server lists surround sound in when asked to ([masterAddress]). */
    const val SURROUND_GROUP = "group_surround"

    private val uriAttribute = Regex("""URI="([^"]*)"""")

    fun isMaster(text: String): Boolean = text.lineSequence().any { it.trim().startsWith("#EXT-X-STREAM-INF") }

    fun parseMaster(text: String): HlsMaster {
        val lines = text.lines().map(String::trim)
        val variants = mutableListOf<HlsVariant>()
        val renditions = mutableListOf<HlsRendition>()
        lines.forEachIndexed { index, line ->
            when {
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val uri = lines.drop(index + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    if (uri != null) {
                        variants += HlsVariant(
                            uri = uri,
                            bandwidth = attribute(line, "BANDWIDTH")?.toLongOrNull() ?: 0L,
                            audioGroup = attribute(line, "AUDIO"),
                            subtitlesGroup = attribute(line, "SUBTITLES"),
                            averageBandwidth = attribute(line, "AVERAGE-BANDWIDTH")?.toLongOrNull(),
                            resolution = attribute(line, "RESOLUTION")?.let(::resolution),
                        )
                    }
                }

                line.startsWith("#EXT-X-MEDIA:") -> {
                    val uri = attribute(line, "URI") ?: return@forEachIndexed
                    renditions += HlsRendition(attribute(line, "TYPE").orEmpty(), attribute(line, "GROUP-ID"), uri)
                }
            }
        }
        return HlsMaster(variants, renditions)
    }

    /** The name of a picture of [size], such as `1920x804`. */
    private fun resolution(size: String): Resolution? {
        val sides = size.split('x').mapNotNull(String::toIntOrNull).filter { it > 0 }
        return if (sides.size == 2) Resolution.of(sides[0], sides[1]) else null
    }

    fun parseMedia(text: String): HlsMediaPlaylist {
        val inits = mutableListOf<String>()
        val segments = mutableListOf<HlsSegment>()
        var start = 0.0
        var duration = 0.0
        var ended = false
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line == "#EXT-X-ENDLIST" -> ended = true

                line.startsWith("#EXT-X-MAP:") -> attribute(line, "URI")?.let { if (it !in inits) inits += it }

                line.startsWith("#EXTINF:") ->
                    duration = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0

                line.isNotEmpty() && !line.startsWith("#") -> {
                    segments += HlsSegment(line, start, duration)
                    start += duration
                    duration = 0.0
                }
            }
        }
        return HlsMediaPlaylist(inits, segments, ended)
    }

    /**
     * Whether [new] is [old] as it is now: the same text, a growing playlist that lists more segments after the same
     * ones (and may have ended since), or a master playlist that retains the existing variant and rendition URIs.
     * A package can gain subtitles when it finishes or a smaller video variant after backfill, and the surround tracks
     * come and go with whether this device asks for them.
     */
    fun continues(old: String, new: String): Boolean {
        if (old == new) return true
        if (isMaster(old) || isMaster(new)) {
            if (!isMaster(old) || !isMaster(new)) return false
            val before = parseMaster(old)
            val after = parseMaster(new)
            return after.variants.map { it.uri }.containsAll(before.variants.map { it.uri }) &&
                after.renditions.map { it.uri }
                    .containsAll(before.renditions.filter { it.groupId != SURROUND_GROUP }.map { it.uri })
        }
        val before = parseMedia(old)
        val after = parseMedia(new)
        return !before.ended && before.segments.isNotEmpty() &&
            after.initUris.take(before.initUris.size) == before.initUris &&
            after.segments.take(before.segments.size) == before.segments
    }

    /** The value of attribute [name] in a tag line such as `#EXT-X-MEDIA:TYPE=AUDIO,URI="a.m3u8"`. */
    fun attribute(line: String, name: String): String? {
        val match = Regex("""(?:^|[:,])$name=("[^"]*"|[^,]*)""").find(line) ?: return null
        return match.groupValues[1].removeSurrounding("\"")
    }

    /**
     * [text] with every URI it references, on its own line or in a `URI="…"` attribute, replaced by [rename].
     * Lines of tags whose URI [rename] maps to null are dropped, along with a variant's URI line.
     */
    fun rewrite(text: String, rename: (String) -> String?): String {
        val out = mutableListOf<String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> out += raw

                line.startsWith("#") -> {
                    val uri = uriAttribute.find(line)?.groupValues?.get(1)
                    if (uri == null) {
                        out += raw
                    } else {
                        rename(uri)?.let { out += line.replace("""URI="$uri"""", """URI="$it"""") }
                    }
                }

                else -> {
                    val renamed = rename(line)
                    if (renamed == null) {
                        // A dropped variant: take its #EXT-X-STREAM-INF line with it.
                        if (out.lastOrNull()?.trim()?.startsWith("#EXT-X-STREAM-INF") ==
                            true
                        ) {
                            out.removeAt(out.lastIndex)
                        }
                    } else {
                        out += renamed
                    }
                }
            }
        }
        return out.joinToString("\n")
    }
}

/**
 * Minimum measured bandwidth for surround sound, in bits per second. Surround adds up to 0.6 Mbit/s.
 * Some players keep the same audio even when they switch to the smaller picture on a slow connection.
 */
const val SURROUND_BANDWIDTH = 5_000_000L

/** The master playlist at [url], optionally with both stereo and surround tracks and a retry variant. */
fun masterAddress(url: String, surround: Boolean, failover: Boolean = false): String =
    masterAddress(url, if (surround) "true" else "", failover)

/** [sound] can also request one group of codecs that the browser supports (see surround.mjs). */
fun masterAddress(url: String, sound: String, failover: Boolean = false): String {
    val query = listOfNotNull("surround=$sound".takeIf { sound.isNotEmpty() }, "failover=true".takeIf { failover })
    val clean = url.substringBefore('#')
    return if (query.isEmpty()) url else clean + (if ('?' in clean) '&' else '?') + query.joinToString("&")
}

/**
 * The master playlist at [url] with every sound but only the picture in [resolution], for a player that can't be held
 * to one of several. It opens [startMs] in, so the player loads nothing before that. Its addresses are whole, so it
 * can be served from anywhere.
 */
suspend fun HlsHttp.masterAlone(url: String, resolution: Resolution, startMs: Long): String {
    val text = text(url)
    val others = Hls.parseMaster(text).variants.filter { it.resolution != resolution }.map { it.uri }
    val start = "${startMs / 1_000}.${(startMs % 1_000).toString().padStart(3, '0')}"
    return Hls.rewrite(text) { uri -> if (uri in others) null else resolveUrl(url, uri) }
        .replaceFirst("#EXTM3U", "#EXTM3U\n#EXT-X-START:TIME-OFFSET=$start,PRECISE=YES")
}

/** [ref] resolved against [base] the way a player resolves a playlist's URIs. */
internal fun resolveUrl(base: String, ref: String): String {
    if (Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(ref)) return ref
    val clean = base.substringBefore('#').substringBefore('?')
    val origin = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/]*").find(clean)?.value.orEmpty()
    if (ref.startsWith("//")) return clean.substringBefore("//") + ref
    if (ref.startsWith("/")) return origin + ref
    val directory = clean.substringBeforeLast('/', missingDelimiterValue = "")
    val parts = (directory.removePrefix(origin) + "/" + ref).split('/').toMutableList()
    val resolved = mutableListOf<String>()
    for ((index, part) in parts.withIndex()) {
        when (part) {
            "." -> Unit
            ".." -> if (resolved.size > 1) resolved.removeAt(resolved.lastIndex)
            else -> if (part.isNotEmpty() || index == 0 || index == parts.lastIndex) resolved += part
        }
    }
    return origin + resolved.joinToString("/")
}

private val safeName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

/** Whether [name] can be a file in one video's folder: no path, no hidden file, nothing a shell would mangle. */
internal fun isSafeFileName(name: String): Boolean = safeName.matches(name) && !name.endsWith(".part")
