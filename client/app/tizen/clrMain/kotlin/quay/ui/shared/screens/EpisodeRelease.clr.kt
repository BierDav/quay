package quay.ui.shared.screens

import kotlinx.datetime.LocalDate

private val ENGLISH = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val GERMAN = listOf("Jan.", "Feb.", "März", "Apr.", "Mai", "Juni", "Juli", "Aug.", "Sept.", "Okt.", "Nov.", "Dez.")

/**
 * As ICU writes it, for the languages Quay has. .NET would need ICU, which is not known to be on every TV; without it all
 * its cultures are in English.
 */
internal actual fun formatEpisodeDate(date: LocalDate, tag: String): String {
    val month = date.month.ordinal
    return when {
        tag == "de-AT" && month == 0 -> "${date.day}. Jän."
        tag == "de" || tag.startsWith("de-") -> "${date.day}. ${GERMAN[month]}"
        else -> "${ENGLISH[month]} ${date.day}"
    }
}

internal actual fun formatFullDate(date: LocalDate, tag: String): String =
    formatEpisodeDate(date, tag) + if (tag == "de" || tag.startsWith("de-")) " ${date.year}" else ", ${date.year}"
