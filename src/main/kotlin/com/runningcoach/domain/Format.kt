package com.runningcoach.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val AMOUNT_MAX_DECIMALS = 2

// `mm:ss`, the minutes and seconds of an `h:mm:ss` time.
private const val MM_SS_LENGTH = 5

/** Shown wherever a figure or value is missing. */
const val MISSING = "–"

/** `m:ss` for a whole number of seconds. */
fun formatMinSec(totalSec: Long): String = "${totalSec / SECONDS_PER_MINUTE}:${(totalSec % SECONDS_PER_MINUTE).toString().padStart(2, '0')}"

/** A race or goal time: `h:mm:ss` from an hour up (`1:27:40`), else `m:ss`. */
fun formatRaceTime(totalSec: Long): String =
    if (totalSec < SECONDS_PER_HOUR) {
        formatMinSec(totalSec)
    } else {
        "${totalSec / SECONDS_PER_HOUR}:${formatMinSec(totalSec % SECONDS_PER_HOUR).padStart(MM_SS_LENGTH, '0')}"
    }

/** The longest goal time a plan takes: a day. */
const val MAX_GOAL_TIME_SEC = 24 * SECONDS_PER_HOUR

/**
 * Whole seconds in a race or goal time typed as `h:mm:ss` or `m:ss` (the inverse of [formatRaceTime]), or null when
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

/** [totalSec] as whole minutes, for example `45 min`. */
fun formatMinutes(totalSec: Double): String = "${wholeMinutes(totalSec)} min"

/** [volume] in [method]'s unit for a reason line: `4.2 mi` or `35 min`. */
internal fun formatVolume(
    method: TrainingMethod,
    volume: Double,
): String =
    when (method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> "${formatOneDecimal(volume / METERS_PER_MILE)} mi"
        VolumeUnit.TIME_SEC -> formatMinutes(volume)
    }

/** `m:ss` for a pace in seconds per mile, rounded half-up to whole seconds. */
fun formatPace(secPerMi: Double): String = formatMinSec(secPerMi.roundToLong())

/**
 * intervals.icu pace-target text `<fast>/mi-<slow>/mi`. The smaller sec/mi value is written first whichever
 * field holds it, because intervals.icu reads the first value as the fast end (AC 140).
 */
fun PaceBand.wireText(): String {
    val fast = minOf(fastSecPerMi, slowSecPerMi)
    val slow = maxOf(fastSecPerMi, slowSecPerMi)
    return "${formatPace(fast)}/mi-${formatPace(slow)}/mi"
}

/** [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`). */
fun formatDecimal(value: Double): String =
    BigDecimal
        .valueOf(value)
        .setScale(AMOUNT_MAX_DECIMALS, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()

private val DISPLAY_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH)

/** [date] as date fields show it: `Tue 1 Dec 2026`. */
fun formatDisplayDate(date: LocalDate): String = date.format(DISPLAY_DATE)

/** [value] with exactly one decimal place (`3.0`, `2.2`). */
fun formatOneDecimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
