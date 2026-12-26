import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.todayIn
import kotlin.time.Clock
import kotlin.time.Instant

fun dateTimeTests() {
    test("reads ISO dates and nothing else") { _ ->
        val date = LocalDate.Formats.ISO.parseOrNull("2028-02-29")
        assertEquals(LocalDate(2028, 2, 29), date)
        assertEquals("2028-02-29", date.toString())
        assertEquals(1, date?.month?.ordinal)
        for (wrong in listOf("", "2027-02-29", "2026-13-01", "2026-00-10", "2026-1-01", "2026/01/01", "2026-01-01T00:00", "0000-01-01", "２０２６-01-01")) {
            assertEquals(null, LocalDate.Formats.ISO.parseOrNull(wrong), wrong)
        }
    }

    test("orders dates") { _ ->
        val days = listOf(LocalDate(2026, 12, 31), LocalDate(2027, 1, 1), LocalDate(2026, 2, 28), LocalDate(2026, 12, 9))
        assertEquals("[2026-02-28, 2026-12-09, 2026-12-31, 2027-01-01]", days.sorted().toString())
        assertEquals(true, days[1] > days[0])
        assertEquals(false, days[0] > LocalDate(2026, 12, 31))
    }

    // The expected values are java.time's, which kotlinx-datetime uses on the JVM.
    test("a day starts at midnight, or when the clocks first show it") { _ ->
        val starts = listOf(
            Triple("2026-12-22", "Europe/Vienna", "2026-12-21T23:00:00Z"),
            Triple("2026-03-29", "Europe/Vienna", "2026-03-28T23:00:00Z"),
            Triple("2026-10-25", "Europe/Vienna", "2026-10-24T22:00:00Z"),
            Triple("2026-07-01", "Asia/Kolkata", "2026-06-30T18:30:00Z"),
            Triple("1969-12-31", "UTC", "1969-12-31T00:00:00Z"),
            // Midnight is skipped, or comes twice.
            Triple("2026-09-06", "America/Santiago", "2026-09-06T04:00:00Z"),
            Triple("2026-03-08", "America/Havana", "2026-03-08T05:00:00Z"),
            Triple("2026-11-01", "America/Havana", "2026-11-01T04:00:00Z"),
        )
        for ((day, zone, start) in starts) {
            val date = checkNotNull(LocalDate.Formats.ISO.parseOrNull(day))
            assertEquals(Instant.parse(start), date.atStartOfDayIn(TimeZone.of(zone)), "$day in $zone")
        }
    }

    test("today depends on the time zone") { _ ->
        val clock = object : Clock {
            override fun now(): Instant = Instant.parse("2026-12-31T23:30:00Z")
        }
        assertEquals(LocalDate(2027, 1, 1), clock.todayIn(TimeZone.of("Europe/Vienna")))
        assertEquals(LocalDate(2026, 12, 31), clock.todayIn(TimeZone.of("America/Havana")))
        assertEquals(true, TimeZone.currentSystemDefault().id.isNotEmpty())
    }

    // The expected values are java.time's.
    test("a moment has another day and hour in each time zone") { _ ->
        val shown = listOf(
            Triple("2023-12-24T23:30:00Z", "Europe/Vienna", "2023-12-25 0:30"),
            Triple("2023-12-24T23:30:00Z", "America/Havana", "2023-12-24 18:30"),
            Triple("2026-07-01T20:15:59.999Z", "Asia/Kolkata", "2026-07-02 1:45"),
            Triple("1969-12-31T23:59:59.500Z", "UTC", "1969-12-31 23:59"),
            // The clocks go from 2 to 3, and in autumn show the hour from 2 to 3 twice.
            Triple("2026-03-29T00:59:00Z", "Europe/Vienna", "2026-03-29 1:59"),
            Triple("2026-03-29T01:00:00Z", "Europe/Vienna", "2026-03-29 3:00"),
            Triple("2026-10-25T00:30:00Z", "Europe/Vienna", "2026-10-25 2:30"),
            Triple("2026-10-25T01:30:00Z", "Europe/Vienna", "2026-10-25 2:30"),
        )
        for ((moment, zone, expected) in shown) {
            val local = Instant.parse(moment).toLocalDateTime(TimeZone.of(zone))
            assertEquals(expected, "${local.date} ${local.hour}:${local.minute.toString().padStart(2, '0')}", "$moment in $zone")
        }
    }

    test("takes the time zone from the host") { _ ->
        try {
            TimeZone.useAsDefault("Asia/Kolkata", 60)
            assertEquals("Asia/Kolkata", TimeZone.currentSystemDefault().id)
            TimeZone.useAsDefault("Nowhere/Unknown", 330)
            val zone = TimeZone.currentSystemDefault()
            assertEquals("Nowhere/Unknown", zone.id)
            assertEquals("2026-12-21T18:30:00Z", LocalDate(2026, 12, 22).atStartOfDayIn(zone).toString())
        } finally {
            TimeZone.useAsDefault(null, null)
        }
    }
}
