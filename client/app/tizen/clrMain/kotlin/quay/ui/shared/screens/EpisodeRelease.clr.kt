package quay.ui.shared.screens

import System.DateTime
import System.Globalization.CultureInfo
import kotlinx.datetime.LocalDate

internal actual fun formatEpisodeDate(date: LocalDate, tag: String): String {
    val culture = CultureInfo.GetCultureInfo(tag)
    // .NET has the language's order of day and month only with the month spelled out.
    val pattern = culture.DateTimeFormat.MonthDayPattern.replace("MMMM", "MMM")
    return DateTime(date.year, date.month.ordinal + 1, date.day).ToString(pattern, culture)
}
