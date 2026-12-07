package com.runningcoach.domain

import kotlinx.datetime.LocalDate

private val SHORT_WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val SHORT_MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** English weekday, day and month, as used in suggestion text. */
fun formatShortDate(date: LocalDate): String = "${SHORT_WEEKDAYS[date.dayOfWeek.ordinal]} ${date.day} ${SHORT_MONTHS[date.monthNumber - 1]}"

/** English weekday, day, month and year, as used in date fields. */
fun formatDisplayDate(date: LocalDate): String {
    val yearOfEra = if (date.year > 0) date.year.toLong() else 1L - date.year
    val year = yearOfEra.toString().padStart(4, '0')
    return "${formatShortDate(date)} ${if (year.length > 4) "+" else ""}$year"
}
