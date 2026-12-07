package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** Inclusive permitted plan duration, counting the initial partial week. */
val PLAN_WEEKS = 6..30
const val DEFAULT_BASE_WEEKS = 10
const val MAINTENANCE_BLOCKS = 4
const val MAINTENANCE_BLOCK_WEEKS = 4
const val MAINTENANCE_WEEKS = MAINTENANCE_BLOCKS * MAINTENANCE_BLOCK_WEEKS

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

/** The first Monday strictly after [today]. */
fun defaultPlanStart(today: LocalDate): LocalDate = mondayOnOrBefore(today).plus(DAYS_PER_WEEK.toInt(), DateTimeUnit.DAY)

/** Weeks from the Monday on or before [start] through [raceDate]'s week, inclusive. */
fun planWeeksBetween(
    start: LocalDate,
    raceDate: LocalDate,
): Long = daysBetweenLong(mondayOnOrBefore(start), mondayOnOrBefore(raceDate)) / DAYS_PER_WEEK + 1

/** The inclusive week count, bounded to [Int]'s range. */
fun planWeeks(
    start: LocalDate,
    raceDate: LocalDate,
): Int = planWeeksBetween(start, raceDate).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
