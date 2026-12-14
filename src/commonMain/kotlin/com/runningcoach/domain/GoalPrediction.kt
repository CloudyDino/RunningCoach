package com.runningcoach.domain

import kotlin.math.ceil

/**
 * The goal time a race plan prefills (SPEC D10, AC 167–169): the race time the anchor VDOT plus the block's expected
 * gain predicts. The gain is 1 VDOT per 8 full weeks (Daniels' Running Formula ch. 16); its +2 cap and rounding every
 * time up to the whole second, the slower side, are app defaults (no book source).
 */
object GoalPrediction {
    private const val WEEKS_PER_VDOT = 8
    private const val MAX_GAIN = 2
    private const val PERCENT = 100

    /** A predicted race [timeSec] in whole seconds, the [vdot] it was read at and the [gain] added to the anchor's. */
    data class Result(
        val timeSec: Int,
        val vdot: Double,
        val gain: Int,
    )

    /** The VDOT gain over [fullWeeks] full weeks, race week included and the lead-in left out; 0 without a race date. */
    private fun gain(fullWeeks: Int?): Int = fullWeeks?.let { minOf(MAX_GAIN, it / WEEKS_PER_VDOT) } ?: 0

    /** The race time over [distanceM] at [anchorVdot] plus [gain], rounded up; null when the VDOT tables cannot pace it. */
    fun predict(
        anchorVdot: Double,
        distanceM: Double,
        fullWeeks: Int?,
    ): Result? {
        val gain = gain(fullWeeks)
        val vdot = anchorVdot + gain
        val timeSec = Vdot.plausibleRaceTimeSecOrNull(vdot, distanceM) ?: return null
        return Result(ceil(timeSec).toInt(), vdot, gain)
    }

    /** [predictedSec] slowed 1% per week of [weeksAway], as time away moves a goal (SPEC AC 217), rounded up. */
    fun withAway(
        predictedSec: Int,
        weeksAway: Int,
    ): Int {
        val total = predictedSec.toLong() * (PERCENT + weeksAway)
        val quotient = total / PERCENT
        return (quotient + if (total % PERCENT > 0) 1 else 0).toInt()
    }
}
