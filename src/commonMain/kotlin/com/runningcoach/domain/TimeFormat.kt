package com.runningcoach.domain

import kotlin.math.roundToInt
import kotlin.math.roundToLong

// `mm:ss`, the minutes and seconds of an `h:mm:ss` time.
private const val MM_SS_LENGTH = 5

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
