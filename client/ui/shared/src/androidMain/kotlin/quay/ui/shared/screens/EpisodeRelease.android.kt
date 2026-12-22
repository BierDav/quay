package quay.ui.shared.screens

import android.text.format.DateFormat
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaLocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal actual fun formatEpisodeDate(date: LocalDate, tag: String): String {
    val locale = Locale.forLanguageTag(tag)
    val pattern = DateFormat.getBestDateTimePattern(locale, "MMMd")
    return date.toJavaLocalDate().format(DateTimeFormatter.ofPattern(pattern, locale))
}
