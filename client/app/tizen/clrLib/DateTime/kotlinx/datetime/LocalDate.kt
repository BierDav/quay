package kotlinx.datetime

import System.DateTime

enum class Month {
    JANUARY,
    FEBRUARY,
    MARCH,
    APRIL,
    MAY,
    JUNE,
    JULY,
    AUGUST,
    SEPTEMBER,
    OCTOBER,
    NOVEMBER,
    DECEMBER,
}

/** Reads a [T] from text in one format. */
interface DateTimeFormat<T> {
    /** What [input] says, or null when it isn't in this format. */
    fun parseOrNull(input: CharSequence): T?
}

/** A day of the calendar in no particular time zone, from the year 1 to 9999. */
class LocalDate(val year: Int, month: Int, val day: Int) : Comparable<LocalDate> {
    init {
        require(year in 1..9999 && month in 1..12 && day in 1..DateTime.DaysInMonth(year, month)) {
            "No such day: $year-$month-$day"
        }
    }

    val month: Month = Month.entries[month - 1]

    private val order: Int = (year * 100 + month) * 100 + day

    override fun compareTo(other: LocalDate): Int = order.compareTo(other.order)

    override fun equals(other: Any?): Boolean = other is LocalDate && order == other.order

    override fun hashCode(): Int = order

    /** As in `2026-01-31`. */
    override fun toString(): String =
        "${year.toString().padStart(4, '0')}-${(month.ordinal + 1).toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    object Formats {
        /** `2026-01-31`. */
        val ISO: DateTimeFormat<LocalDate> = object : DateTimeFormat<LocalDate> {
            override fun parseOrNull(input: CharSequence): LocalDate? {
                val text = input.toString()
                val digits = text.length == 10 && text[4] == '-' && text[7] == '-' &&
                    text.indices.all { it == 4 || it == 7 || text[it] in '0'..'9' }
                if (!digits) return null
                val year = text.substring(0, 4).toInt()
                val month = text.substring(5, 7).toInt()
                val day = text.substring(8, 10).toInt()
                val exists = year >= 1 && month in 1..12 && day in 1..DateTime.DaysInMonth(year, month)
                return if (exists) LocalDate(year, month, day) else null
            }
        }
    }
}

/** A day and what a clock shows on it, in no particular time zone. Only to the minute here. */
class LocalDateTime internal constructor(val date: LocalDate, val hour: Int, val minute: Int)
