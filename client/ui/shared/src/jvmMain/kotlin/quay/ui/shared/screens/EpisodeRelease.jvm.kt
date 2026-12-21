package quay.ui.shared.screens

import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaLocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal actual fun formatEpisodeDate(date: LocalDate, tag: String): String {
    val formatter = DateTimeFormatter.ofLocalizedPattern("MMMd").withLocale(Locale.forLanguageTag(tag))
    return date.toJavaLocalDate().format(formatter)
}
