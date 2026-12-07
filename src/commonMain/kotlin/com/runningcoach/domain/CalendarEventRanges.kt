package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** Covered days of intervals.icu events, whose end timestamp is exclusive. */
object CalendarEventRanges {
    private const val DATE_LENGTH = 10

    /**
     * The last day covered by an event starting [start] whose exclusive end is [endDateLocal] (AC 21);
     * a missing or earlier end covers [start] alone. An end after midnight still covers its own day.
     */
    fun lastCoveredDay(
        start: LocalDate,
        endDateLocal: String?,
    ): LocalDate {
        val end = endDateLocal ?: return start
        val endDate = LocalDate.parse(end.take(DATE_LENGTH))
        val midnight = end.drop(DATE_LENGTH).none { it in '1'..'9' }
        return maxOf(if (midnight) endDate.minus(1, DateTimeUnit.DAY) else endDate, start)
    }

    /** Events whose covered range overlaps [from] through [to], inclusive. */
    fun overlapping(
        events: List<CalendarEvent>,
        from: LocalDate,
        to: LocalDate,
    ): List<CalendarEvent> = events.filter { it.date <= to && it.lastDate >= from }
}
