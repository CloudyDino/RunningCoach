package com.runningcoach.domain

import kotlin.math.ceil
import kotlin.math.floor

/**
 * The domain's float tolerances and whole-unit rounding, in one place so the generator and the rules round alike.
 * [UNIT_SLACK] is measured in rounding units (a quotient such as volume ÷ a tenth of a mile); [VOLUME_EPSILON] in the
 * method's volume unit, metres or seconds.
 */
internal object VolumeMath {
    /** How near, in units, a quotient may sit to a whole number and still count as it: float error, never volume. */
    const val UNIT_SLACK = 1e-6

    /** Float tolerance on volume comparisons, in metres or seconds, so a run built exactly at a limit is not over it. */
    const val VOLUME_EPSILON = 1e-6

    /**
     * Whole [unit]s strictly inside [value], landing a hair under the exact quotient so a total summed from floored
     * parts never exceeds its budget by float error: an exact multiple gives one unit fewer.
     */
    fun floorUnits(
        value: Double,
        unit: Double,
    ): Int = floor(value / unit - UNIT_SLACK).toInt()

    /** Whole [unit]s in [value], an exact multiple kept whole despite float error (2.8 mi is 28 tenths). */
    fun wholeUnits(
        value: Double,
        unit: Double,
    ): Int = floor(value / unit + UNIT_SLACK).toInt()

    /** Whole [unit]s that cover [value], an exact multiple not rounded up by float error. */
    fun ceilUnits(
        value: Double,
        unit: Double,
    ): Int = ceil(value / unit - UNIT_SLACK).toInt()
}
