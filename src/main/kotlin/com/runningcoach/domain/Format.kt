package com.runningcoach.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

private const val AMOUNT_MAX_DECIMALS = 2

/** [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`). */
actual fun formatDecimal(value: Double): String =
    BigDecimal
        .valueOf(value)
        .setScale(AMOUNT_MAX_DECIMALS, RoundingMode.HALF_UP)
        .stripTrailingZeros()
        .toPlainString()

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
