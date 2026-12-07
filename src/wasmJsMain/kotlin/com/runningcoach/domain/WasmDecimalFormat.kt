package com.runningcoach.domain

// Kotlin/Wasm's conversions can differ from JVM BigDecimal at large magnitudes; JS uses correctly rounded conversions.
private fun shortestDecimal(value: Double): String = js("value.toString()")

private fun parseDecimal(value: String): Double = js("Number(value)")

private fun rounded(
    value: Double,
    scale: Int,
    fixed: Boolean,
    preserveNegativeZero: Boolean,
): String = roundedDecimal(value, scale, fixed, preserveNegativeZero, shortestDecimal(value))

actual fun formatDecimal(value: Double): String = rounded(value, 2, fixed = false, preserveNegativeZero = false)

private fun fixedDecimal(
    value: Double,
    scale: Int,
): String =
    when {
        value.isNaN() -> "NaN"
        value == Double.POSITIVE_INFINITY -> "Infinity"
        value == Double.NEGATIVE_INFINITY -> "-Infinity"
        else -> rounded(value, scale, fixed = true, preserveNegativeZero = true)
    }

actual fun formatOneDecimal(value: Double): String = fixedDecimal(value, 1)

internal actual fun formatThreeDecimal(value: Double): String = fixedDecimal(value, 3)

actual fun distanceFigure(
    metres: Double,
    unit: DistanceUnit,
): String =
    when (unit) {
        DistanceUnit.MI -> formatOneDecimal(metres / unit.metres)
        DistanceUnit.KM ->
            formatDecimal(parseDecimal(rounded(metres / unit.metres, 1, fixed = true, preserveNegativeZero = false)))
    }

internal actual fun roundIntegralDecimal(
    value: Double,
    mode: DecimalRounding,
): Double =
    parseDecimal(
        roundedDecimal(value, 0, fixed = false, preserveNegativeZero = false, representation = shortestDecimal(value), mode = mode),
    )

internal actual fun ceilingOneDecimal(value: Double): String =
    roundedDecimal(
        value,
        1,
        fixed = false,
        preserveNegativeZero = false,
        representation = shortestDecimal(value),
        mode = DecimalRounding.CEILING,
    )
