package com.runningcoach.domain

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale

private val dateLocale = Locale.ENGLISH
val DAY_MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", dateLocale)
val DAY_MONTH_YEAR: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", dateLocale)
private val displayDate = DateTimeFormatter.ofPattern("EEE d MMM yyyy", dateLocale)
private val weekdayDayMonth = DateTimeFormatter.ofPattern("EEE d MMM", dateLocale)
private val dateInput = DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM yyyy").toFormatter(dateLocale)
private val whitespace = Regex("""\s+""")

fun formatShortDate(date: LocalDate): String = date.format(weekdayDayMonth)

fun formatDisplayDate(date: LocalDate): String = date.format(displayDate)

fun parseDisplayDateJava(text: String): LocalDate? {
    val trimmed = text.trim()
    return try {
        LocalDate.parse(trimmed)
    } catch (e: DateTimeParseException) {
        val words = trimmed.split(whitespace)
        val dayMonthYear = if (words.size == 4) words.drop(1) else words
        try {
            LocalDate.parse(dayMonthYear.joinToString(" "), dateInput)
        } catch (e: DateTimeParseException) {
            null
        }
    }
}
