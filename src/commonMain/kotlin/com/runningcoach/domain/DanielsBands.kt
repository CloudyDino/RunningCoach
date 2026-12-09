package com.runningcoach.domain

import kotlin.math.max

/**
 * Daniels' limits on a generated Daniels plan's runs and his weekly-mileage bands (Daniels' Running Formula, 4th ed.,
 * ch. 4 and ch. 13). A week's band is read from the weekly target it is built at, a taper or race week taking its plan's
 * peak week's.
 *
 * - Every week: no run longer than [MAX_RUN_SEC] at the slow end of the E band (ch. 4's 150-minute L run; going past it
 *   only adds injury risk, user decision 2026-12-09), except as far as holding the current volume over the plan's runs
 *   needs: the band never cuts a plan below the volume the athlete runs now ([maxRun]).
 * - Starter, under [STARTER_BELOW_M]: no T work short of Daniels' minimum of [MIN_T_WORK_M] (ch. 4); with T at most 10%
 *   of the week, no Starter week has one, so a T session there is run easy at the same volume.
 * - Standard, from [STARTER_BELOW_M] to under [UPPER_FROM_M]: the method's structure as it is.
 * - Upper, from [UPPER_FROM_M]: in a week of at least [UPPER_SHARE_MIN_RUNS] runs, the long run at most
 *   [UPPER_LONG_RUN_SHARE] of the week (ch. 4: L runs the lesser of 25% of weekly mileage and 150 minutes at 40+ mi a
 *   week). A week of fewer runs cannot keep every run under 25%, so a 3-run plan builds no week into the band, and one
 *   already at it holds its current volume.
 *
 * App defaults (no book source): the 25 mi edge (Pfitzinger's lowest tier, already the readiness tier), reading a
 * week's band from its target, judging the 25% to within [ProgressionRule.roundingTolerance], as rule 1 judges the
 * generator's rounding, and the generator weighing it only through a race plan's peak week when it picks a layout.
 */
object DanielsBands {
    const val STARTER_BELOW_MILES = 25
    const val UPPER_FROM_MILES = 40
    const val STARTER_BELOW_M = STARTER_BELOW_MILES * METERS_PER_MILE
    const val UPPER_FROM_M = UPPER_FROM_MILES * METERS_PER_MILE
    const val UPPER_LONG_RUN_SHARE = 0.25
    const val MAX_RUN_SEC = 150 * SECONDS_PER_MINUTE
    const val UPPER_SHARE_MIN_RUNS = 4
    const val MIN_T_WORK_M = 3 * METERS_PER_MILE

    /** [MAX_RUN_SEC] at [easySlowSecPerMi], in metres: Daniels' longest run at the runner's easy pace. */
    fun paceMaxRun(easySlowSecPerMi: Double): Double = MAX_RUN_SEC / easySlowSecPerMi * METERS_PER_MILE

    /**
     * The longest run a plan of [runsPerWeek] runs from a [currentVolume] week holds, in metres: [paceMaxRun], or, where
     * that many runs of it fall short of the current volume, an even share of it, which the plan never builds below.
     */
    fun maxRun(
        easySlowSecPerMi: Double,
        currentVolume: Double,
        runsPerWeek: Int,
    ): Double = max(paceMaxRun(easySlowSecPerMi), currentVolume / runsPerWeek)

    /**
     * Whether a long run of [run] keeps a Daniels plan's cap of [maxRun] metres in its week of [weekRuns] metres, the run
     * included, [cappedRuns] of them held to a day's cap counting as runs fewer: never past [maxRun], and in a week of
     * [UPPER_FROM_M] or more with at least [UPPER_SHARE_MIN_RUNS] other runs, within [UPPER_LONG_RUN_SHARE] of it, where
     * [upperShare]: the generator leaves a race plan's taper and race weeks out when it weighs whether a layout fits, as
     * they shrink around a kept long run. True with no cap (a plan from before it was stored, or of another method).
     */
    fun longRunKeepsCap(
        run: Double,
        weekRuns: List<Double>,
        cappedRuns: Int,
        maxRun: Double?,
        upperShare: Boolean = true,
    ): Boolean {
        if (maxRun == null) return true
        if (run > maxRun + VolumeMath.VOLUME_EPSILON) return false
        val week = weekRuns.sum()
        if (!upperShare || week < UPPER_FROM_M - VolumeMath.VOLUME_EPSILON) return true
        return weekRuns.size - cappedRuns < UPPER_SHARE_MIN_RUNS ||
            run <= UPPER_LONG_RUN_SHARE * week + ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M) + VolumeMath.VOLUME_EPSILON
    }
}
