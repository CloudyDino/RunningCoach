package com.runningcoach.domain

import kotlin.math.roundToInt

/**
 * The shared weekly-volume progression rule (AC 47-50, 144): regain through tiers of established prior volume, then
 * build by one per-session step per weekly run after each hold. Volumes are in the method unit (metres or seconds).
 */
object ProgressionRule {
    /** Fractions of established prior volume the regain regime steps through (AC 49). */
    val REGAIN_TIERS = listOf(1.0 / 3, 0.5, 0.75, 1.0)

    /** Weeks each level below established prior volume is held (AC 49). */
    const val REGAIN_HOLD_WEEKS = 2

    /** Weeks each build level is held before it rises (AC 47, 48). */
    const val BUILD_HOLD_WEEKS = 4

    /** Most per-session steps one build rise may add, however many runs a week (AC 47). */
    const val MAX_BUILD_RISE_STEPS = 10

    /** Easy pace assumed for the Singles time step when no E band is known: an app default of 10:00/mi. */
    private const val DEFAULT_EASY_SEC_PER_MI = 600.0

    /** Relative slack so a level a rounding error short of a tier counts as having reached it. */
    private const val TIER_TOLERANCE = 1e-9

    /** The unit's rounding step: one mile for distance, one minute for time. */
    fun volumeStep(unit: VolumeUnit): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> METERS_PER_MILE
            VolumeUnit.TIME_SEC -> SECONDS_PER_MINUTE.toDouble()
        }

    /**
     * One run's share of a build rise: 1 mi for distance; for time, a mile at [easyFastSecPerMi] (the E band's fast
     * bound) rounded to the nearest whole minute and at least one minute (AC 48).
     */
    fun perSessionStep(
        unit: VolumeUnit,
        easyFastSecPerMi: Double?,
    ): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> METERS_PER_MILE
            VolumeUnit.TIME_SEC -> {
                val minutes = ((easyFastSecPerMi ?: DEFAULT_EASY_SEC_PER_MI) / SECONDS_PER_MINUTE).roundToInt().coerceAtLeast(1)
                (minutes * SECONDS_PER_MINUTE).toDouble()
            }
        }

    /**
     * Full-week levels for weeks 1..[buildWeeks], week 1 at [current], with no ceiling or per-run guard. Below
     * [established] each level is held [REGAIN_HOLD_WEEKS] then rises to the next regain tier (AC 49); from
     * [established], or from week 1 without regain, each level is held [BUILD_HOLD_WEEKS] from the week it was first
     * reached then rises by the build step (AC 47, 48, 50). Empty when [buildWeeks] is not positive.
     */
    fun levels(
        current: Double,
        established: Double?,
        runsPerWeek: Int,
        perSessionStep: Double,
        buildWeeks: Int,
    ): List<Double> {
        val result = mutableListOf<Double>()
        var level = current
        var weeksAtLevel = 0
        repeat(buildWeeks) {
            val hold = if (regaining(level, established)) REGAIN_HOLD_WEEKS else BUILD_HOLD_WEEKS
            if (weeksAtLevel >= hold) {
                level = nextLevel(level, established, runsPerWeek, perSessionStep)
                weeksAtLevel = 0
            }
            result += level
            weeksAtLevel++
        }
        return result
    }

    /** The largest allowed one-week rise from [previous]: to the next regain tier below [established], else one build rise. */
    fun maxRise(
        previous: Double,
        established: Double?,
        runsPerWeek: Int,
        perSessionStep: Double,
    ): Double = nextLevel(previous, established, runsPerWeek, perSessionStep) - previous

    /** The per-run cap plus one per-session step: no run may be longer than this (AC 56). */
    fun perRunLimit(
        recentBaseline: Double,
        earlierPlanLongest: Double,
        perSessionStep: Double,
    ): Double = maxOf(recentBaseline, earlierPlanLongest) + perSessionStep

    /**
     * The recent-run baseline: [recentLongest], but when it is absent or [floor] is set (an edited current volume),
     * at least [current] ÷ [runsPerWeek] rounded to [roundingStep] (AC 56).
     */
    fun baselineRun(
        recentLongest: Double?,
        current: Double,
        runsPerWeek: Int,
        floor: Boolean,
        roundingStep: Double,
    ): Double {
        if (recentLongest != null && !floor) return recentLongest
        val share = (current / runsPerWeek / roundingStep).roundToInt() * roundingStep
        return maxOf(recentLongest ?: 0.0, share)
    }

    private fun regaining(
        level: Double,
        established: Double?,
    ): Boolean = nextTier(level, established) != null

    /** The first regain tier above [level], or null when [level] has reached [established] (within float rounding). */
    private fun nextTier(
        level: Double,
        established: Double?,
    ): Double? = established?.let { e -> REGAIN_TIERS.map { it * e }.firstOrNull { it > level + TIER_TOLERANCE * e } }

    /** The level after [previous]: the first regain tier above it while below [established], else one build rise. */
    private fun nextLevel(
        previous: Double,
        established: Double?,
        runsPerWeek: Int,
        perSessionStep: Double,
    ): Double = nextTier(previous, established) ?: (previous + minOf(runsPerWeek, MAX_BUILD_RISE_STEPS) * perSessionStep)
}
