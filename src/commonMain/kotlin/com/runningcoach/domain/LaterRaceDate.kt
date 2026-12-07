package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/** The earliest race on the same weekday whose peak begins after an overlapping return window. */
internal fun laterRaceDate(
    raceDate: LocalDate,
    peakMonday: LocalDate,
    windows: List<ReturnWindow>,
): LocalDate? {
    val raceMonday = mondayOnOrBefore(raceDate)
    val lastDay =
        windows
            .filter { it.last >= peakMonday && it.first < raceMonday.plus(1, DateTimeUnit.WEEK) }
            .maxOfOrNull { it.last } ?: return null
    val weeksFromPeak = daysBetweenLong(peakMonday, raceMonday) / DAYS_PER_WEEK
    var weeks = 1 + weeksFromPeak
    var monday = mondayOnOrBefore(lastDay)
    while (weeks != 0L) {
        val step = weeks.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        monday = monday.plus(step, DateTimeUnit.WEEK)
        weeks -= step
    }
    return monday.plus(raceDate.dayOfWeek.ordinal, DateTimeUnit.DAY)
}
