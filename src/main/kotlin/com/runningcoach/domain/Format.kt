package com.runningcoach.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val AMOUNT_MAX_DECIMALS = 2

/** Shown wherever a figure or value is missing. */
const val MISSING = "–"

/** `m:ss` for a whole number of seconds. */
fun formatMinSec(totalSec: Long): String = "${totalSec / SECONDS_PER_MINUTE}:${(totalSec % SECONDS_PER_MINUTE).toString().padStart(2, '0')}"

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

/** [value] with exactly one decimal place (`3.0`, `2.2`). */
fun formatOneDecimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
