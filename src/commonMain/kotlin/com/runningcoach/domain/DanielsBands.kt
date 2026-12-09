package com.runningcoach.domain

/**
 * Daniels' weekly-mileage bands for generated Daniels plans (Daniels' Running Formula, 4th ed., ch. 4 and ch. 13): a
 * week's band is read from the weekly target it is built at, a taper or race week taking its plan's peak week's.
 *
 * - Starter, under [STARTER_BELOW_M]: a T session only once it holds Daniels' minimum of [MIN_T_WORK_M] of T work
 *   (ch. 4); with T at most 10% of the week, no Starter week holds one.
 * - Standard, from [STARTER_BELOW_M] to under [UPPER_FROM_M]: the method's structure as it is.
 * - Upper, from [UPPER_FROM_M]: no run longer than [UPPER_MAX_RUN_SEC] at the slow end of the E band, and, in a week of
 *   at least [UPPER_SHARE_MIN_RUNS] runs, the long run at most [UPPER_LONG_RUN_SHARE] of the week (ch. 4: L runs the
 *   lesser of 25% of weekly mileage and 150 minutes at 40+ mi a week). A week of fewer runs cannot keep every run under
 *   25%, so a 3-run plan builds no week into the band, and one already at it holds its current volume.
 *
 * App defaults (no book source): the 25 mi edge (Pfitzinger's lowest tier, already the readiness tier), reading a
 * week's band from its target, and judging the 25% to within [ProgressionRule.roundingTolerance], as rule 1 judges
 * the generator's rounding.
 */
object DanielsBands {
    const val STARTER_BELOW_MILES = 25
    const val UPPER_FROM_MILES = 40
    const val STARTER_BELOW_M = STARTER_BELOW_MILES * METERS_PER_MILE
    const val UPPER_FROM_M = UPPER_FROM_MILES * METERS_PER_MILE
    const val UPPER_LONG_RUN_SHARE = 0.25
    const val UPPER_MAX_RUN_SEC = 150 * SECONDS_PER_MINUTE
    const val UPPER_SHARE_MIN_RUNS = 4
    const val MIN_T_WORK_M = 3 * METERS_PER_MILE

    /** The longest run an Upper week holds, in metres: [UPPER_MAX_RUN_SEC] at [easySlowSecPerMi]. */
    fun upperMaxRun(easySlowSecPerMi: Double): Double = UPPER_MAX_RUN_SEC / easySlowSecPerMi * METERS_PER_MILE

    /**
     * Whether a long run of [run] keeps the Upper band's cap of [maxRun] metres in its week of [weekRuns] metres, the run
     * included, [cappedRuns] of them held to a day's cap counting as runs fewer: true for a week under [UPPER_FROM_M]
     * and with no cap (a plan built under no Upper week).
     */
    fun longRunKeepsUpperCap(
        run: Double,
        weekRuns: List<Double>,
        cappedRuns: Int,
        maxRun: Double?,
    ): Boolean {
        if (maxRun == null) return true
        val week = weekRuns.sum()
        if (week < UPPER_FROM_M - VolumeMath.VOLUME_EPSILON) return true
        if (run > maxRun + VolumeMath.VOLUME_EPSILON) return false
        return weekRuns.size - cappedRuns < UPPER_SHARE_MIN_RUNS ||
            run <= UPPER_LONG_RUN_SHARE * week + ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M) + VolumeMath.VOLUME_EPSILON
    }
}
