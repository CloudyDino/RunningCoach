package com.runningcoach.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * The Monday on or before [date]: the first day of its Monday-to-Sunday week, and the folder start intervals.icu dates
 * a plan starting on [date] from (SPEC AC 129).
 */
fun mondayOnOrBefore(date: LocalDate): LocalDate = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** [date]'s week index counted from the Monday [folderStart]: 0 for that week, negative before it. */
fun weekIndexFrom(
    folderStart: LocalDate,
    date: LocalDate,
): Int = Math.floorDiv(ChronoUnit.DAYS.between(folderStart, date), DAYS_PER_WEEK.toLong()).toInt()
