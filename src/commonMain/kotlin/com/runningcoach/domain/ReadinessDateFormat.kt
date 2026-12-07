package com.runningcoach.domain

import kotlinx.datetime.LocalDate

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** Match the desktop's English `d MMM yyyy` date presentation. */
internal fun formatReadinessDate(date: LocalDate): String {
    val yearOfEra = if (date.year > 0) date.year.toLong() else 1L - date.year
    val year = yearOfEra.toString().padStart(4, '0')
    return "${date.day} ${MONTHS[date.month.ordinal]} ${if (yearOfEra > 9999) "+" else ""}$year"
}
