package com.runningcoach.domain

import kotlinx.datetime.LocalDate

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val WEEKDAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/** Match the desktop's English `d MMM yyyy` date presentation. */
internal fun formatEnglishDate(date: LocalDate): String {
    val yearOfEra = if (date.year > 0) date.year.toLong() else 1L - date.year
    val year = yearOfEra.toString().padStart(4, '0')
    return "${date.day} ${MONTHS[date.month.ordinal]} ${if (yearOfEra > 9999) "+" else ""}$year"
}

/** Match the desktop's English `EEE d MMM yyyy` date presentation. */
internal fun formatEnglishWeekdayDate(date: LocalDate): String = "${WEEKDAYS[date.dayOfWeek.ordinal]} ${formatEnglishDate(date)}"

/** Match the desktop's English `EEE d MMM` date presentation. */
internal fun formatEnglishShortDate(date: LocalDate): String = "${WEEKDAYS[date.dayOfWeek.ordinal]} ${formatEnglishDayMonth(date)}"

/** Match the desktop's English `d MMM` date presentation. */
internal fun formatEnglishDayMonth(date: LocalDate): String = "${date.day} ${MONTHS[date.month.ordinal]}"
