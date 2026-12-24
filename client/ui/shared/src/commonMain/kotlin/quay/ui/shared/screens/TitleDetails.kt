@file:Suppress("MatchingDeclarationName") // The page's end is what the file is about, not its facts.

package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import quay.data.model.Resolution
import quay.data.model.StorageUse
import quay.data.model.StoredVideo
import quay.data.model.VideoInfo
import quay.data.model.soundByLanguage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.title_about
import quay.ui.resources.title_full_hd
import quay.ui.resources.title_genres
import quay.ui.resources.title_original_title
import quay.ui.resources.title_release_year
import quay.ui.resources.title_runtime
import quay.ui.resources.title_season
import quay.ui.resources.title_status
import quay.ui.resources.title_storage
import quay.ui.resources.title_storage_per_hour
import quay.ui.resources.title_storage_picture
import quay.ui.resources.title_storage_saved
import quay.ui.resources.title_storage_small
import quay.ui.resources.title_storage_stereo
import quay.ui.resources.title_storage_subtitles
import quay.ui.resources.title_storage_surround
import quay.ui.resources.title_storage_uploaded
import quay.ui.resources.title_storage_video
import quay.ui.resources.title_storage_videos
import quay.ui.resources.title_technical
import quay.ui.resources.title_technical_bitrate
import quay.ui.resources.title_technical_more
import quay.ui.resources.title_technical_picture
import quay.ui.resources.title_technical_small
import quay.ui.resources.title_technical_sound
import quay.ui.resources.title_technical_subtitles
import quay.ui.resources.title_up_to
import quay.ui.shared.tv.LocalTvMode
import quay.ui.shared.tv.tvRingShape
import kotlin.math.roundToInt

/** What the catalogue knows of a title, for [TitleDetails]. */
internal data class TitleFacts(
    val originalTitle: String?,
    val year: Int?,
    val runtimeMinutes: Int?,
    val status: String?,
    val genres: List<String>,
)

/** Catalogue facts come first. The summaries below them only appear once a video has something to show. */
@Composable
internal fun TitleDetails(facts: TitleFacts, stored: List<StoredVideo>, modifier: Modifier = Modifier) {
    val about = aboutFacts(facts)
    val storage = remember(stored) { StorageUse.of(stored) }
    val media = remember(stored) { MediaInfo(stored) }
    if (about.isEmpty() && storage == null && !media.available) return
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).widthIn(max = 1440.dp)) {
        val wide = maxWidth >= 720.dp
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (about.isNotEmpty()) {
                About(about, columns = if (wide) about.size else 2)
            }
            if (wide && media.available && storage != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    VideoDetails(media, storage, Modifier.weight(1f))
                    StorageDetails(storage, Modifier.weight(1f))
                }
            } else {
                if (media.available) VideoDetails(media, storage)
                if (storage != null) StorageDetails(storage)
            }
        }
    }
}

/** Between a text that a TV remote can focus and the ring around it. */
internal val TextRingPadding = 6.dp

@Composable
private fun About(facts: List<Pair<String, String>>, columns: Int) {
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val remote = if (LocalTvMode.current) {
        Modifier.tvRingShape(12.dp, TextRingPadding).focusable(interactionSource = interactions)
    } else {
        Modifier
    }
    Column(
        modifier = Modifier.fillMaxWidth().then(remote).padding(bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            quayString(Res.string.title_about),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        for (line in facts.chunked(columns)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for ((label, value) in line) {
                    Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                        Text(
                            label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(value, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                    }
                }
            }
        }
    }
}

/** One part of [StorageUse] with the colour that stands for it in the bar and the legend. */
private class StoragePart(val label: String, val bytes: Long, val color: Color)

@Composable
private fun storageParts(use: StorageUse): List<StoragePart> {
    val colors = MaterialTheme.colorScheme
    val card = colors.surfaceContainerLow
    return listOf(
        StoragePart(quayString(Res.string.title_storage_picture), use.parts.video, colors.primary),
        StoragePart(quayString(Res.string.title_storage_small), use.parts.small, colors.tertiary),
        StoragePart(
            quayString(Res.string.title_storage_surround),
            use.parts.surround,
            colors.primary.copy(alpha = 0.6f).compositeOver(card),
        ),
        StoragePart(
            quayString(Res.string.title_storage_stereo),
            use.parts.stereo,
            colors.tertiary.copy(alpha = 0.6f).compositeOver(card),
        ),
        StoragePart(quayString(Res.string.title_storage_subtitles), use.parts.subtitles, colors.outline),
    ).filter { it.bytes > 0 }
}

@Composable
private fun StorageDetails(use: StorageUse, modifier: Modifier = Modifier) {
    val parts = storageParts(use)
    DetailDisclosure(
        title = quayString(Res.string.title_storage),
        modifier = modifier,
        summary = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    formatFileBytes(use.total),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                StorageBar(parts, whole = maxOf(use.total, use.uploadedBytes))
            }
        },
    ) {
        StorageBreakdown(use, parts)
    }
}

@Composable
private fun StorageBreakdown(use: StorageUse, parts: List<StoragePart>) {
    val saved = use.saved?.let { (it * PERCENT).roundToInt() }?.takeIf { it > 0 }
    val notes = listOfNotNull(
        when {
            use.seasons.isEmpty() -> null
            use.videos == 1 -> quayString(Res.string.title_storage_video)
            else -> quayString(Res.string.title_storage_videos, use.videos)
        },
        use.uploadedBytes.takeIf { it > 0 }?.let { quayString(Res.string.title_storage_uploaded, formatFileBytes(it)) },
        saved?.let { quayString(Res.string.title_storage_saved, it) },
        use.bytesPerHour?.let { quayString(Res.string.title_storage_per_hour, formatFileBytes(it)) },
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (notes.isNotEmpty()) {
            Text(
                notes.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (part in parts) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(part.color, CircleShape))
                Text(
                    part.label,
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(partSize(part.bytes), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (use.seasons.size > 1) SeasonBars(use.seasons)
    }
}

/** Subtitle tracks are often far smaller than the 1 MB minimum shown for downloads. */
private fun partSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> formatFileBytes(bytes)
}

/** [parts] side by side, each as wide as its share of [whole]; the rest stays empty. The legend says it all. */
@Composable
private fun StorageBar(parts: List<StoragePart>, whole: Long) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val used = parts.sumOf { it.bytes }
    Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(track).clearAndSetSemantics {}) {
        // Keep the saved space to scale even when a tiny part needs a minimum width to be visible.
        Row(
            modifier = Modifier.fillMaxWidth(used.toFloat() / whole),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            for (part in parts) {
                val share = maxOf(part.bytes.toFloat() / used, SMALLEST_SHARE)
                Box(Modifier.weight(share).fillMaxHeight().background(part.color))
            }
        }
    }
}

/** What each season takes, against the largest one. */
@Composable
private fun SeasonBars(seasons: List<Pair<Int, Long>>) {
    val largest = seasons.maxOf { it.second }.coerceAtLeast(1)
    val color = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((season, bytes) in seasons) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    quayString(Res.string.title_season, season),
                    modifier = Modifier.width(76.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                Box(Modifier.weight(1f).height(6.dp).clip(CircleShape).background(track)) {
                    Box(Modifier.fillMaxWidth(bytes.toFloat() / largest).fillMaxHeight().background(color, CircleShape))
                }
                Text(
                    formatFileBytes(bytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** So thin a part of the bar can still be seen. */
private const val SMALLEST_SHARE = 0.012f
private const val PERCENT = 100

@Composable
private fun aboutFacts(facts: TitleFacts): List<Pair<String, String>> = listOfNotNull(
    facts.originalTitle?.takeIf { it.isNotBlank() }?.let { quayString(Res.string.title_original_title) to it },
    facts.year?.let { quayString(Res.string.title_release_year) to it.toString() },
    facts.runtimeMinutes?.takeIf { it > 0 }?.let {
        quayString(Res.string.title_runtime) to formatDuration(it)
    },
    facts.status?.takeIf { it.isNotBlank() }?.let { quayString(Res.string.title_status) to it },
    facts.genres.takeIf { it.isNotEmpty() }?.let { quayString(Res.string.title_genres) to it.joinToString(", ") },
)

/** Keep a mixed season's distinct formats, without repeating a track for every episode. */
private class MediaInfo(stored: List<StoredVideo>) {
    val pictures = stored.mapNotNull { it.picture }.filter { it.width > 0 && it.height > 0 }
        .distinct().sortedByDescending { it.width * it.height }
    val resolutions = pictures.map { Resolution.of(it.width, it.height) }.distinct()
    val tracks = stored.flatMap { it.audio }.distinct()
    val audio = soundByLanguage(tracks)
    val subtitles = stored.flatMap { it.subtitles }.map { languageName(it.language) }.distinct()
    val available = pictures.isNotEmpty() || audio.isNotEmpty() || subtitles.isNotEmpty()
}

@Composable
private fun VideoDetails(media: MediaInfo, use: StorageUse?, modifier: Modifier = Modifier) {
    val resolution = media.resolutions.maxOrNull()?.let {
        val name = if (it == Resolution.FULL_HD) quayString(Res.string.title_full_hd) else it.shortName
        if (media.resolutions.size > 1) quayString(Res.string.title_up_to, name) else name
    }
    val languages = shortList(media.audio.keys.map(::languageName))
        ?: shortList(media.subtitles)?.let { "${quayString(Res.string.title_technical_subtitles)} · $it" }
    DetailDisclosure(
        title = quayString(Res.string.title_technical),
        modifier = modifier,
        summary = {
            Text(
                listOfNotNull(resolution, languages).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (media.pictures.isNotEmpty()) {
                FormatRow(
                    quayString(Res.string.title_technical_picture),
                    media.pictures.joinToString("\n", transform = VideoInfo::format),
                )
            }
            use?.pictureBitrate?.let { FormatRow(quayString(Res.string.title_technical_bitrate), formatBitrate(it)) }
            use?.smallBitrate?.let { FormatRow(quayString(Res.string.title_technical_small), formatBitrate(it)) }
            if (media.audio.isNotEmpty()) {
                FormatRow(quayString(Res.string.title_technical_sound), media.audioFormats())
            }
            if (media.subtitles.isNotEmpty()) {
                FormatRow(quayString(Res.string.title_technical_subtitles), media.subtitles.joinToString(", "))
            }
        }
    }
}

@Composable
private fun FormatRow(label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    BoxWithConstraints(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        if (maxWidth < 300.dp * LocalDensity.current.fontScale) {
            Column {
                Text(label, style = type.bodySmall, color = colors.onSurfaceVariant)
                Text(value, style = type.bodyMedium)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, Modifier.widthIn(max = 112.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                Text(value, Modifier.weight(1f), style = type.bodyMedium, textAlign = TextAlign.End)
            }
        }
    }
}

private fun VideoInfo.format(): String {
    val range = when {
        !hdr -> null
        hdrFormat == VideoInfo.DOLBY_VISION -> "Dolby Vision"
        else -> hdrFormat?.uppercase() ?: "HDR"
    }
    return listOfNotNull("$width × $height", codecName(codec).ifBlank { null }, range).joinToString(" · ")
}

private fun MediaInfo.audioFormats() = audio.entries.joinToString("\n") { (language, sound) ->
    val formats = tracks.filter { it.language == language }.mapNotNull { it.codec?.let(::codecName) }.distinct()
    val format = listOfNotNull(
        formats.joinToString(" / ").ifBlank { null },
        sound?.layout,
        "Atmos".takeIf { sound?.atmos == true },
    ).joinToString(" ")
    listOfNotNull(languageName(language), format.ifBlank { null }).joinToString(" · ")
}

/** The first two of [names] and how many more there are, or null for none. */
@Composable
private fun shortList(names: List<String>): String? {
    if (names.isEmpty()) return null
    val first = names.take(2).joinToString(", ")
    return if (names.size > 2) quayString(Res.string.title_technical_more, first, names.size - 2) else first
}

private fun formatBitrate(bits: Long): String {
    val tenths = (bits / 100_000.0).roundToInt().coerceAtLeast(1)
    return "${tenths / 10}.${tenths % 10} Mbit/s"
}

private fun codecName(codec: String): String = when (codec) {
    "h264" -> "H.264"
    "ac3" -> "AC-3"
    "eac3" -> "E-AC-3"
    else -> codec.uppercase()
}

/** What languages call themselves, by their ISO 639 codes of three letters (some have two) and of two. */
private val languageNames: Map<String, String> = listOf(
    "English" to listOf("eng", "en"),
    "Deutsch" to listOf("deu", "ger", "de"),
    "Français" to listOf("fra", "fre", "fr"),
    "Español" to listOf("spa", "es"),
    "Italiano" to listOf("ita", "it"),
    "Português" to listOf("por", "pt"),
    "Nederlands" to listOf("nld", "dut", "nl"),
    "Svenska" to listOf("swe", "sv"),
    "Norsk" to listOf("nor", "nob", "no", "nb"),
    "Dansk" to listOf("dan", "da"),
    "Suomi" to listOf("fin", "fi"),
    "Polski" to listOf("pol", "pl"),
    "Čeština" to listOf("ces", "cze", "cs"),
    "Magyar" to listOf("hun", "hu"),
    "Türkçe" to listOf("tur", "tr"),
    "Русский" to listOf("rus", "ru"),
    "Українська" to listOf("ukr", "uk"),
    "日本語" to listOf("jpn", "ja"),
    "한국어" to listOf("kor", "ko"),
    "中文" to listOf("zho", "chi", "zh"),
    "العربية" to listOf("ara", "ar"),
    "हिन्दी" to listOf("hin", "hi"),
).flatMap { (name, codes) -> codes.map { it to name } }.toMap()

/** How the language with this ISO 639 code calls itself, which needs no translation; the code for one not listed. */
internal fun languageName(code: String): String =
    languageNames[code.lowercase().substringBefore('-')] ?: code.uppercase()
