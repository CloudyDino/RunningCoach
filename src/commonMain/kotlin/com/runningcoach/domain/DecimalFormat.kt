package com.runningcoach.domain

/** Shown wherever a figure or value is missing. */
const val MISSING = "–"

/** [value] rounded half-up to at most two decimal places, without trailing zeros (`5`, `0.4`, `2.25`). */
expect fun formatDecimal(value: Double): String

/** [value] with exactly one decimal place (`3.0`, `2.2`). */
expect fun formatOneDecimal(value: Double): String

/** [value] with exactly three decimal places. */
internal expect fun formatThreeDecimal(value: Double): String

/**
 * [metres] in [unit] as a title states a run's distance: one decimal in miles, or up to one decimal in kilometres.
 */
expect fun distanceFigure(
    metres: Double,
    unit: DistanceUnit,
): String

internal enum class DecimalRounding { HALF_UP, FLOOR, CEILING }

/** A decimal value rounded to an integral value, as BigDecimal.valueOf rounds it. */
internal expect fun roundIntegralDecimal(
    value: Double,
    mode: DecimalRounding,
): Double

/** A decimal value rounded toward positive infinity to one fractional digit, with trailing zeros removed. */
internal expect fun ceilingOneDecimal(value: Double): String

/**
 * Rounds the shortest decimal representation, rather than multiplying the binary value, to match the desktop's
 * BigDecimal.valueOf and Formatter half-up behavior.
 */
internal fun roundedDecimal(
    value: Double,
    scale: Int,
    fixed: Boolean,
    preserveNegativeZero: Boolean,
    representation: String = value.toString(),
    mode: DecimalRounding = DecimalRounding.HALF_UP,
): String {
    require(value.isFinite()) { "A finite decimal value is required" }
    val negative = value.toBits() < 0
    val unsigned = representation.removePrefix("-")
    val exponentAt = unsigned.indexOfAny(charArrayOf('e', 'E'))
    val mantissa = if (exponentAt < 0) unsigned else unsigned.substring(0, exponentAt)
    val exponent = if (exponentAt < 0) 0 else unsigned.substring(exponentAt + 1).toInt()
    val dot = mantissa.indexOf('.').let { if (it < 0) mantissa.length else it }
    val digits = mantissa.replace(".", "")
    val cut = dot + exponent + scale
    val magnitude =
        when {
            cut <= 0 -> "0"
            cut < digits.length -> digits.substring(0, cut)
            else -> digits.padEnd(cut, '0')
        }.toCharArray()
    val discardedNonzero = cut < digits.length && digits.substring(cut.coerceAtLeast(0)).any { it != '0' }
    val roundUp =
        when (mode) {
            DecimalRounding.HALF_UP -> cut >= 0 && cut < digits.length && digits[cut] >= '5'
            DecimalRounding.FLOOR -> negative && discardedNonzero
            DecimalRounding.CEILING -> !negative && discardedNonzero
        }
    var carry = roundUp
    for (i in magnitude.lastIndex downTo 0) {
        if (!carry) break
        if (magnitude[i] == '9') {
            magnitude[i] = '0'
        } else {
            magnitude[i]++
            carry = false
        }
    }
    val rounded = (if (carry) "1" else "") + magnitude.concatToString()
    val padded = rounded.padStart(scale + 1, '0')
    val integer = padded.dropLast(scale).trimStart('0').ifEmpty { "0" }
    val fraction = padded.takeLast(scale).let { if (fixed) it else it.trimEnd('0') }
    val sign = if (negative && (preserveNegativeZero || padded.any { it != '0' })) "-" else ""
    return sign + integer + if (fraction.isEmpty()) "" else ".$fraction"
}
