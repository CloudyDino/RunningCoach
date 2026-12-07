package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** The days [first] through [last] inclusive: an away stretch, a layoff, or what a return window follows. */
data class DateStretch(
    val first: LocalDate,
    val last: LocalDate,
) {
    val days: Int get() = daysBetween(first, last) + 1

    /** Every date of the stretch, [first] to [last]. */
    val dates: List<LocalDate>
        get() {
            val end = last.plus(1, DateTimeUnit.DAY)
            require(first <= end) { "Start date must not be after the exclusive end date" }
            return generateSequence(first) { it.plus(1, DateTimeUnit.DAY) }.takeWhile { it < end }.toList()
        }
}

// kotlinx-datetime saturates large differences; desktop previously narrowed the full difference to Int.
internal fun daysBetween(
    first: LocalDate,
    last: LocalDate,
): Int = daysBetweenLong(first, last).toInt()

internal fun daysBetweenLong(
    first: LocalDate,
    last: LocalDate,
): Long = last.dayIndex() - first.dayIndex()

private fun LocalDate.dayIndex(): Long {
    val y = year.toLong()
    val m = month.ordinal + 1

    fun floorDiv(
        value: Long,
        divisor: Long,
    ): Long = value / divisor - if (value % divisor < 0) 1 else 0
    val leap = y % 4 == 0L && (y % 100 != 0L || y % 400 == 0L)
    val adjustment =
        if (m <= 2) {
            0
        } else if (leap) {
            1
        } else {
            2
        }
    return 365 * y + floorDiv(y + 3, 4) - floorDiv(y + 99, 100) + floorDiv(y + 399, 400) +
        (367 * m - 362) / 12 + day - 1 - adjustment
}

/** [dates] grouped into maximal stretches of consecutive days, earliest first. */
fun stretchesOf(dates: Collection<LocalDate>): List<DateStretch> {
    val stretches = mutableListOf<DateStretch>()
    for (date in dates.distinct().sorted()) {
        val last = stretches.lastOrNull()
        if (last != null && last.last.plus(1, DateTimeUnit.DAY) == date) {
            stretches[stretches.lastIndex] = last.copy(last = date)
        } else {
            stretches += DateStretch(date, date)
        }
    }
    return stretches
}
