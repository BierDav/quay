package quay.ui.shared.screens

import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaLocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal actual fun formatEpisodeDate(date: LocalDate, tag: String): String = format(date, tag, "MMMd")

internal actual fun formatFullDate(date: LocalDate, tag: String): String = format(date, tag, "yMMMd")

private fun format(date: LocalDate, tag: String, fields: String): String {
    val formatter = DateTimeFormatter.ofLocalizedPattern(fields).withLocale(Locale.forLanguageTag(tag))
    return date.toJavaLocalDate().format(formatter)
}
