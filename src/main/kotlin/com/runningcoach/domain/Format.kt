package com.runningcoach.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale

private const val AMOUNT_MAX_DECIMALS = 2

/** [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`). */
actual fun formatDecimal(value: Double): String =
    BigDecimal
        .valueOf(value)
        .setScale(AMOUNT_MAX_DECIMALS, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()

/** The one locale every shown date is written and read in: English names, so September is `Sep` everywhere. */
val DATE_LOCALE: Locale = Locale.ENGLISH

private const val DAY_MONTH_YEAR_PATTERN = "d MMM yyyy"

/** `9 Dec` */
val DAY_MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", DATE_LOCALE)

/** `9 Dec 2026` */
val DAY_MONTH_YEAR: DateTimeFormatter = DateTimeFormatter.ofPattern(DAY_MONTH_YEAR_PATTERN, DATE_LOCALE)

private val DISPLAY_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE $DAY_MONTH_YEAR_PATTERN", DATE_LOCALE)

/** `Mon 8 Feb` */
val WEEKDAY_DAY_MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", DATE_LOCALE)

/** [DAY_MONTH_YEAR] read in any letter case. */
private val DAY_MONTH_YEAR_INPUT: DateTimeFormatter =
    DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(DAY_MONTH_YEAR_PATTERN).toFormatter(DATE_LOCALE)

private val WHITESPACE = Regex("""\s+""")

/** Words in the shown form: weekday, day, month and year. */
private const val DISPLAY_DATE_WORDS = 4

/**
 * [date] as a suggestion's text or a plan name states it, where the year is plain: `Mon 8 Feb` (DESIGN "Dates"); never
 * the ISO form.
 */
fun formatShortDate(date: LocalDate): String = date.format(WEEKDAY_DAY_MONTH)

/** [date] as date fields show it: `Tue 1 Dec 2026`. */
fun formatDisplayDate(date: LocalDate): String = date.format(DISPLAY_DATE)

/**
 * Typed [text] as a date, the inverse of [formatDisplayDate]: ISO `2026-12-01`, or `Tue 1 Dec 2026` with any weekday
 * or none, in any letter case; null when it is neither.
 */
fun parseDisplayDate(text: String): LocalDate? {
    val trimmed = text.trim()
    return try {
        LocalDate.parse(trimmed)
    } catch (e: DateTimeParseException) {
        // The weekday is dropped, so editing the shown day never needs the weekday corrected as well.
        val words = trimmed.split(WHITESPACE)
        val dayMonthYear = if (words.size == DISPLAY_DATE_WORDS) words.drop(1) else words
        try {
            LocalDate.parse(dayMonthYear.joinToString(" "), DAY_MONTH_YEAR_INPUT)
        } catch (e: DateTimeParseException) {
            null
        }
    }
}

/**
 * [metres] in [unit] as a title states a run's distance: to one decimal place in miles (`4.0`, `4.5`); to 0.1 km in
 * kilometres, a whole kilometre without its decimal (`7.2`, `16`), as the plan's steps write them (QA-6).
 */
actual fun distanceFigure(
    metres: Double,
    unit: DistanceUnit,
): String =
    when (unit) {
        DistanceUnit.MI -> formatOneDecimal(metres / unit.metres)
        DistanceUnit.KM -> formatDecimal(BigDecimal.valueOf(metres / unit.metres).setScale(1, RoundingMode.HALF_UP).toDouble())
    }

/** [value] with exactly one decimal place (`3.0`, `2.2`). */
actual fun formatOneDecimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value)

internal actual fun formatThreeDecimal(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

internal actual fun roundIntegralDecimal(
    value: Double,
    mode: DecimalRounding,
): Double =
    BigDecimal
        .valueOf(value)
        .setScale(
            0,
            when (mode) {
                DecimalRounding.HALF_UP -> RoundingMode.HALF_UP
                DecimalRounding.FLOOR -> RoundingMode.FLOOR
                DecimalRounding.CEILING -> RoundingMode.CEILING
            },
        ).toDouble()

internal actual fun ceilingOneDecimal(value: Double): String =
    BigDecimal
        .valueOf(value)
        .setScale(1, RoundingMode.CEILING)
        .stripTrailingZeros()
        .toPlainString()
