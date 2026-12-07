package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus

/** The days [first] through [last] inclusive: an away stretch, a layoff, or what a return window follows. */
data class DateStretch(
    val first: LocalDate,
    val last: LocalDate,
) {
    val days: Int get() = first.daysUntil(last) + 1

    /** Every date of the stretch, [first] to [last]. */
    val dates: List<LocalDate>
        get() {
            val end = last.plus(1, DateTimeUnit.DAY)
            require(first <= end) { "Start date must not be after the exclusive end date" }
            return generateSequence(first) { it.plus(1, DateTimeUnit.DAY) }.takeWhile { it < end }.toList()
        }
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
