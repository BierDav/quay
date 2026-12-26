package kotlinx.datetime

import System.DateTime
import System.DateTimeOffset
import System.TimeSpan
import System.TimeZoneInfo
import kotlin.time.Clock
import kotlin.time.Instant

/** The rules of one place's clocks, from the time zone database of the system. */
class TimeZone internal constructor(internal val info: TimeZoneInfo) {
    val id: String get() = info.Id

    override fun equals(other: Any?): Boolean = other is TimeZone && id == other.id

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String = id

    companion object {
        private var default: TimeZone? = null

        fun currentSystemDefault(): TimeZone = default ?: TimeZone(TimeZoneInfo.Local)

        /**
         * Not in kotlinx-datetime. The default from now on, for a system that .NET can't read it from: the zone called [zoneId],
         * else one that is always [offsetMinutes] ahead of UTC, else .NET's own.
         */
        fun useAsDefault(zoneId: String?, offsetMinutes: Int?) {
            val named = zoneId?.let { runCatching { of(it) }.getOrNull() }
            default = named ?: offsetMinutes?.let {
                val id = zoneId ?: "UTC offset $it min"
                TimeZone(TimeZoneInfo.CreateCustomTimeZone(id, TimeSpan.FromMinutes(it.toDouble()), id, id))
            }
        }

        /** The zone called [zoneId], as in `Europe/Vienna`. */
        fun of(zoneId: String): TimeZone = TimeZone(TimeZoneInfo.FindSystemTimeZoneById(zoneId))
    }
}

/** The day it is now in [timeZone]. */
fun Clock.todayIn(timeZone: TimeZone): LocalDate = now().toLocalDateTime(timeZone).date

/** What the calendar and the clocks in [timeZone] show at this moment. */
fun Instant.toLocalDateTime(timeZone: TimeZone): LocalDateTime {
    val local = TimeZoneInfo.ConvertTime(DateTimeOffset.FromUnixTimeMilliseconds(toEpochMilliseconds()), timeZone.info)
    return LocalDateTime(LocalDate(local.Year, local.Month, local.Day), local.Hour, local.Minute)
}

/** When this day begins in [timeZone]: midnight, or the first moment after it where the clocks skip midnight. */
fun LocalDate.atStartOfDayIn(timeZone: TimeZone): Instant {
    var local = DateTime(year, month.ordinal + 1, day)
    while (timeZone.info.IsInvalidTime(local)) local = local.AddMinutes(1.0)
    // Where the clocks go back over midnight, the day begins the first time they show it: with the greater offset.
    val offset = if (timeZone.info.IsAmbiguousTime(local)) {
        timeZone.info.GetAmbiguousTimeOffsets(local).maxOf { it.Ticks }
    } else {
        timeZone.info.GetUtcOffset(local).Ticks
    }
    return Instant.fromEpochSeconds((local.Ticks - offset) / TICKS_PER_SECOND - SECONDS_BEFORE_1970)
}

private const val TICKS_PER_SECOND = 10_000_000L

/** From the year 1, where .NET's ticks begin. */
private const val SECONDS_BEFORE_1970 = 62_135_596_800L
