package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** English weekday, day and month, as used in suggestion text. */
fun formatShortDate(date: LocalDate): String = formatEnglishShortDate(date)

/** English weekday, day, month and year, as used in date fields. */
fun formatDisplayDate(date: LocalDate): String = formatEnglishWeekdayDate(date)
