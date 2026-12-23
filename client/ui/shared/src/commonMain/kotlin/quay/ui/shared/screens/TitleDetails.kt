@file:Suppress("MatchingDeclarationName") // The page's end is what the file is about, not its facts.

package quay.ui.shared.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import quay.data.model.StorageUse
import quay.data.model.StoredVideo
import quay.data.model.SurroundSound
import quay.data.model.soundByLanguage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.title_about
import quay.ui.resources.title_details
import quay.ui.resources.title_genres
import quay.ui.resources.title_minutes
import quay.ui.resources.title_original_title
import quay.ui.resources.title_release_year
import quay.ui.resources.title_runtime
import quay.ui.resources.title_season
import quay.ui.resources.title_status
import quay.ui.resources.title_storage
import quay.ui.resources.title_storage_picture
import quay.ui.resources.title_storage_saved
import quay.ui.resources.title_storage_small
import quay.ui.resources.title_storage_stereo
import quay.ui.resources.title_storage_subtitles
import quay.ui.resources.title_storage_surround
import quay.ui.resources.title_storage_uploaded
import quay.ui.resources.title_storage_videos
import quay.ui.resources.title_technical
import quay.ui.resources.title_technical_bitrate
import quay.ui.resources.title_technical_more
import quay.ui.resources.title_technical_per_hour
import quay.ui.resources.title_technical_picture
import quay.ui.resources.title_technical_small
import quay.ui.resources.title_technical_sound
import quay.ui.resources.title_technical_subtitles
import quay.ui.shared.tv.LocalTvMode
import kotlin.math.roundToInt

/** What the catalogue knows of a title, for [TitleDetails]. */
internal data class TitleFacts(
    val originalTitle: String?,
    val year: Int?,
    val runtimeMinutes: Int?,
    val status: String?,
    val genres: List<String>,
)

/**
 * The end of a title's page: how much room its videos take on the server and what for, what they are made of, and
 * what the catalogue knows. The first two stand side by side where there is room, and are left out for a title
 * without videos.
 */
@Composable
internal fun TitleDetails(facts: TitleFacts, stored: List<StoredVideo>, modifier: Modifier = Modifier) {
    val use = remember(stored) { StorageUse.of(stored) }
    val technical = technicalFacts(stored, use)
    val about = aboutFacts(facts)
    if (use == null && technical.isEmpty() && about.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            quayString(Res.string.title_details),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        )
        BoxWithConstraints(Modifier.widthIn(max = 1440.dp)) {
            val wide = maxWidth >= 720.dp
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (wide && use != null && technical.isNotEmpty()) {
                    Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StorageCard(use, Modifier.weight(1f).fillMaxHeight())
                        FactsCard(
                            quayString(Res.string.title_technical),
                            technical,
                            Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                } else {
                    use?.let { StorageCard(it) }
                    if (technical.isNotEmpty()) FactsCard(quayString(Res.string.title_technical), technical)
                }
                if (about.isNotEmpty()) {
                    FactsCard(quayString(Res.string.title_about), about, columns = if (wide) WIDE_COLUMNS else COLUMNS)
                }
            }
        }
    }
}

private const val COLUMNS = 2
private const val WIDE_COLUMNS = 5

/** A card of the details, in the look of the downloads page. A TV's remote stops at it, which scrolls it into view. */
@Composable
private fun DetailsCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val remote = if (LocalTvMode.current) Modifier.focusable(interactionSource = interactions) else Modifier
    Surface(
        modifier = modifier.fillMaxWidth().then(remote)
            .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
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

/** What the videos take: the sum, a bar of its parts as long as the uploads were, and a show's seasons compared. */
@Composable
private fun StorageCard(use: StorageUse, modifier: Modifier = Modifier) {
    val parts = storageParts(use)
    val saved = use.saved?.let { (it * PERCENT).roundToInt() }?.takeIf { it > 0 }
    DetailsCard(quayString(Res.string.title_storage), modifier) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                formatFileBytes(use.total),
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            val notes = listOfNotNull(
                if (use.seasons.isNotEmpty()) quayString(Res.string.title_storage_videos, use.videos) else null,
                if (use.uploadedBytes > 0) {
                    quayString(Res.string.title_storage_uploaded, formatFileBytes(use.uploadedBytes))
                } else {
                    null
                },
                saved?.let { quayString(Res.string.title_storage_saved, it) },
            )
            Text(
                notes.joinToString(" · "),
                modifier = Modifier.padding(bottom = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        StorageBar(parts, whole = maxOf(use.total, use.uploadedBytes))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (part in parts) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(part.color, CircleShape))
                    Text(
                        part.label,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        formatFileBytes(part.bytes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (use.seasons.size > 1) SeasonBars(use.seasons)
    }
}

/** [parts] side by side, each as wide as its share of [whole]; the rest stays empty. The legend says it all. */
@Composable
private fun StorageBar(parts: List<StoragePart>, whole: Long) {
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(
        modifier = Modifier.fillMaxWidth().height(14.dp).clip(CircleShape).background(track).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val shares = parts.map { maxOf(it.bytes.toFloat() / whole, SMALLEST_SHARE) }
        parts.forEachIndexed { i, part -> Box(Modifier.weight(shares[i]).fillMaxHeight().background(part.color)) }
        val rest = 1f - shares.sum()
        if (rest > SMALLEST_SHARE) Spacer(Modifier.weight(rest))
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

/** [facts] as values over their labels, [columns] to a line. */
@Composable
private fun FactsCard(
    title: String,
    facts: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
    columns: Int = COLUMNS,
) {
    DetailsCard(title, modifier) {
        for (line in facts.chunked(columns)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for ((label, value) in line) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(value, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
                        Text(
                            label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun aboutFacts(facts: TitleFacts): List<Pair<String, String>> = listOfNotNull(
    facts.originalTitle?.takeIf { it.isNotBlank() }?.let { quayString(Res.string.title_original_title) to it },
    facts.year?.let { quayString(Res.string.title_release_year) to it.toString() },
    facts.runtimeMinutes?.takeIf { it > 0 }?.let {
        quayString(Res.string.title_runtime) to quayString(Res.string.title_minutes, it)
    },
    facts.status?.takeIf { it.isNotBlank() }?.let { quayString(Res.string.title_status) to it },
    facts.genres.takeIf { it.isNotEmpty() }?.let { quayString(Res.string.title_genres) to it.joinToString(", ") },
)

@Composable
private fun technicalFacts(stored: List<StoredVideo>, use: StorageUse?): List<Pair<String, String>> {
    val picture = stored.mapNotNull { it.picture }.filter { it.width > 0 }.maxByOrNull { it.width * it.height }
    val sound = soundByLanguage(stored.flatMap { it.audio })
        .map { (language, surround) -> listOfNotNull(languageName(language), surround?.label).joinToString(" ") }
    val subtitles = stored.flatMap { it.subtitles }.map { languageName(it.language) }.distinct()
    return listOfNotNull(
        picture?.let {
            quayString(Res.string.title_technical_picture) to "${it.width} × ${it.height} · ${codecName(it.codec)}"
        },
        use?.pictureBitrate?.let { quayString(Res.string.title_technical_bitrate) to formatBitrate(it) },
        use?.smallBitrate?.let { quayString(Res.string.title_technical_small) to formatBitrate(it) },
        use?.bytesPerHour?.let { quayString(Res.string.title_technical_per_hour) to formatFileBytes(it) },
        shortList(sound)?.let { quayString(Res.string.title_technical_sound) to it },
        shortList(subtitles)?.let { quayString(Res.string.title_technical_subtitles) to it },
    )
}

/** The first two of [names] and how many more there are, or null for none. */
@Composable
private fun shortList(names: List<String>): String? {
    if (names.isEmpty()) return null
    val first = names.take(2).joinToString(", ")
    return if (names.size > 2) quayString(Res.string.title_technical_more, first, names.size - 2) else first
}

private val SurroundSound.label: String
    get() = when {
        atmos -> "Atmos"
        channels == 6 -> "5.1"
        channels == 8 -> "7.1"
        else -> "Surround"
    }

private fun formatBitrate(bits: Long): String {
    val tenths = (bits / 100_000.0).roundToInt().coerceAtLeast(1)
    return "${tenths / 10}.${tenths % 10} Mbit/s"
}

private fun codecName(codec: String): String = when (codec) {
    "h264" -> "H.264"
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
