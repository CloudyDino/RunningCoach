package com.runningcoach.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val AMOUNT_MAX_DECIMALS = 2

// `mm:ss`, the minutes and seconds of an `h:mm:ss` time.
private const val MM_SS_LENGTH = 5

/** Shown wherever a figure or value is missing. */
const val MISSING = "–"

/** A whole number of seconds as a duration: `h:mm:ss` from an hour up (`1:27:40`), else `m:ss` (`59:59`). */
fun formatDuration(totalSec: Long): String =
    if (totalSec < SECONDS_PER_HOUR) {
        "${totalSec / SECONDS_PER_MINUTE}:${(totalSec % SECONDS_PER_MINUTE).toString().padStart(2, '0')}"
    } else {
        "${totalSec / SECONDS_PER_HOUR}:${formatDuration(totalSec % SECONDS_PER_HOUR).padStart(MM_SS_LENGTH, '0')}"
    }

/** The longest goal time a plan takes: a day. */
const val MAX_GOAL_TIME_SEC = 24 * SECONDS_PER_HOUR

/**
 * A step's time as titles and step lists write it: whole minutes as `65 min`, under a minute as `20 s`, otherwise
 * `4:30 min` under an hour and `1:05:30` from one up.
 */
fun stepDurationText(seconds: Int): String =
    when {
        seconds % SECONDS_PER_MINUTE == 0 -> "${seconds / SECONDS_PER_MINUTE} min"
        seconds < SECONDS_PER_MINUTE -> "$seconds s"
        seconds < SECONDS_PER_HOUR -> "${formatDuration(seconds.toLong())} min"
        else -> formatDuration(seconds.toLong())
    }

/**
 * Whole seconds in a race or goal time typed as `h:mm:ss` or `m:ss` (the inverse of [formatDuration]), or null when
 * [text] is neither, has minutes or seconds of 60 or more, is not positive or does not fit an Int.
 */
fun parseRaceTime(text: String): Int? {
    val parts = text.trim().split(":").map { it.toIntOrNull() ?: return null }
    if (parts.size !in 2..3 || parts.any { it < 0 } || parts.drop(1).any { it >= SECONDS_PER_MINUTE }) return null
    val seconds = parts.fold(0L) { total, part -> total * SECONDS_PER_MINUTE + part }
    return seconds.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
}

/** A race goal typed as for [parseRaceTime], or null when it is not one or is longer than [MAX_GOAL_TIME_SEC]. */
fun parseGoalTime(text: String): Int? = parseRaceTime(text)?.takeIf { it <= MAX_GOAL_TIME_SEC }

/** [totalSec] in whole minutes, rounded half-up. */
fun wholeMinutes(totalSec: Double): Int = (totalSec / SECONDS_PER_MINUTE).roundToInt()

/** [n] [unit]s, or `1 [unit]`: "1 week", "3 weeks", "0 runs". */
fun countOf(
    n: Long,
    unit: String,
): String = if (n == 1L) "1 $unit" else "$n ${unit}s"

/** [countOf] for an [Int] count. */
fun countOf(
    n: Int,
    unit: String,
): String = countOf(n.toLong(), unit)

/** [totalSec] as whole minutes, for example `45 min`. */
fun formatMinutes(totalSec: Double): String = "${wholeMinutes(totalSec)} min"

/** [volume] in [method]'s unit for a reason line, a distance in the plan's [unit]: `4.2 mi`, `6.8 km` or `35 min`. */
internal fun formatVolume(
    method: TrainingMethod,
    volume: Double,
    unit: DistanceUnit = DistanceUnit.MI,
): String =
    when (method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> "${formatOneDecimal(volume / unit.metres)} ${unit.label}"
        VolumeUnit.TIME_SEC -> formatMinutes(volume)
    }

/** `m:ss` for a pace in seconds per mile, rounded half-up to whole seconds. */
fun formatPace(secPerMi: Double): String = formatDuration(secPerMi.roundToLong())

/**
 * intervals.icu pace-target text `<fast>/mi-<slow>/mi`, or `<fast>/km-<slow>/km` in [unit] km (QA-6). The smaller
 * value is written first whichever field holds it, because intervals.icu reads the first value as the fast end (AC 140).
 */
fun PaceBand.wireText(unit: DistanceUnit = DistanceUnit.MI): String {
    val perUnit = unit.metres / METERS_PER_MILE
    val fast = minOf(fastSecPerMi, slowSecPerMi) * perUnit
    val slow = maxOf(fastSecPerMi, slowSecPerMi) * perUnit
    return "${formatPace(fast)}/${unit.label}-${formatPace(slow)}/${unit.label}"
}

/** [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`). */
fun formatDecimal(value: Double): String =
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
fun distanceFigure(
    metres: Double,
    unit: DistanceUnit,
): String =
    when (unit) {
        DistanceUnit.MI -> formatOneDecimal(metres / unit.metres)
        DistanceUnit.KM -> formatDecimal(BigDecimal.valueOf(metres / unit.metres).setScale(1, RoundingMode.HALF_UP).toDouble())
    }

/** [value] with exactly one decimal place (`3.0`, `2.2`). */
fun formatOneDecimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
