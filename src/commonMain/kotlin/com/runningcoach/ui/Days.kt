package com.runningcoach.ui

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.daysUntil
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** Day and week steps the screens take through dates, as kotlinx-datetime spells them. */
internal fun LocalDate.plusDays(days: Int): LocalDate = plus(days, DateTimeUnit.DAY)

internal fun LocalDate.plusDays(days: Long): LocalDate = plus(days, DateTimeUnit.DAY)

internal fun LocalDate.minusDays(days: Int): LocalDate = minus(days, DateTimeUnit.DAY)

internal fun LocalDate.minusDays(days: Long): LocalDate = minus(days, DateTimeUnit.DAY)

internal fun LocalDate.plusWeeks(weeks: Int): LocalDate = plus(weeks, DateTimeUnit.WEEK)

internal fun LocalDate.plusWeeks(weeks: Long): LocalDate = plus(weeks, DateTimeUnit.WEEK)

internal fun LocalDate.minusWeeks(weeks: Int): LocalDate = minus(weeks, DateTimeUnit.WEEK)

internal fun LocalDate.minusWeeks(weeks: Long): LocalDate = minus(weeks, DateTimeUnit.WEEK)

internal fun LocalDate.plusMonths(months: Int): LocalDate = plus(months, DateTimeUnit.MONTH)

internal fun LocalDate.minusMonths(months: Int): LocalDate = minus(months, DateTimeUnit.MONTH)

/** Whole days from this date to [other]: negative when [other] is earlier. */
internal fun LocalDate.daysTo(other: LocalDate): Long = daysUntil(other).toLong()

/** The Sunday on or after [date]: the last day of its Monday-to-Sunday week. */
internal fun sundayOnOrAfter(date: LocalDate): LocalDate = date.plusDays(DayOfWeek.SUNDAY.ordinal - date.dayOfWeek.ordinal)

internal fun YearMonth.plusMonths(months: Int): YearMonth = plus(months, DateTimeUnit.MONTH)

internal fun YearMonth.minusMonths(months: Int): YearMonth = minus(months, DateTimeUnit.MONTH)
