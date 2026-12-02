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
}
