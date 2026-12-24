package quay.ui.shared.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.todayIn
import quay.ui.i18n.LocalQuayLanguage
import quay.ui.i18n.quayString
import quay.ui.resources.Res
import quay.ui.resources.title_coming
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** A playable episode can be watched even if its advertised air date is still in the future. */
internal fun announcedDate(airDate: String?, playable: Boolean, today: LocalDate): LocalDate? {
    if (playable || airDate == null) return null
    return LocalDate.Formats.ISO.parseOrNull(airDate)?.takeIf { it > today }
}

/** The air date is a calendar day in the viewer's time zone. Retire the label even if the page stays open. */
@Composable
fun episodeReleaseLabel(airDate: String?, playable: Boolean): String? {
    if (playable || airDate == null) return null
    val zone = TimeZone.currentSystemDefault()
    val date = announcedDate(airDate, playable, Clock.System.todayIn(zone)) ?: return null
    val released by produceState(false, date, zone) {
        // Browser timers cannot represent a single delay longer than about 25 days.
        val release = date.atStartOfDayIn(zone)
        while (Clock.System.now() < release) {
            delay(minOf(release - Clock.System.now(), 1.days))
        }
        value = true
    }
    if (released) return null
    val tag = LocalQuayLanguage.current.uiTag
    val shortDate = remember(date, tag) { formatEpisodeDate(date, tag) }
    return quayString(Res.string.title_coming, shortDate)
}

/** Formats the month and day in the order used by the selected UI language. */
internal expect fun formatEpisodeDate(date: LocalDate, tag: String): String

/** Formats a day with its year, such as "24 Dec 2023", as the selected UI language writes it. */
internal expect fun formatFullDate(date: LocalDate, tag: String): String
