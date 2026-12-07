package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** The Monday on or before [date]. */
fun mondayOnOrBefore(date: LocalDate): LocalDate = date.minus(date.dayOfWeek.ordinal, DateTimeUnit.DAY)

/** [date]'s week index counted from the Monday [folderStart], negative before it. */
fun weekIndexFrom(
    folderStart: LocalDate,
    date: LocalDate,
): Int {
    val days = daysBetweenLong(folderStart, date)
    return (days / DAYS_PER_WEEK - if (days % DAYS_PER_WEEK < 0) 1 else 0).toInt()
}

/**
 * 1 when [requestedStart] falls after [folderStart] in its first week, so week 0 is a partial lead-in; otherwise 0.
 */
fun leadInWeeks(
    folderStart: LocalDate,
    requestedStart: LocalDate?,
): Int = if (requestedStart != null && daysBetweenLong(folderStart, requestedStart) in 1L until DAYS_PER_WEEK) 1 else 0
