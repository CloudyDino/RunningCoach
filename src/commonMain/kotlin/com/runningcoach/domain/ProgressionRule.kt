package com.runningcoach.domain

import kotlin.math.roundToInt

/**
 * The athlete volumes a plan's progression is built from, in the method's unit (SPEC AC 40, 43, 56, 65, 150):
 * [currentVolume] (null without recent runs), [establishedVolume], [recentInjury] (an injury in the last
 * `Analytics.RECENT_INJURY_WEEKS` weeks, which turns regain off), [recentLongestRun] and [currentVolumeEdited] (a
 * current volume the user typed, which floors the per-run baseline) and [peakWeek], the biggest week of the past year
 * (`Analytics.peakWeek12`, null without one). `Analytics.volumeBasis` computes it from history; a generated plan's
 * record stores the one it was built from, all but [peakWeek], which only caps the default target ([NewTerritory]).
 */
data class ProgressionBasis(
    val currentVolume: Double? = null,
    val establishedVolume: Double? = null,
    val recentInjury: Boolean = false,
    val recentLongestRun: Double? = null,
    val currentVolumeEdited: Boolean = false,
    val peakWeek: Double? = null,
    /** Dated, comparable runs in the 30 days before the plan request, in this basis's method unit. */
    val recentRuns: List<RunVolume> = emptyList(),
) {
    /** The prior volume the ramp may regain toward: [establishedVolume], but none after a recent injury (AC 150). */
    val regainVolume: Double? get() = establishedVolume.takeUnless { recentInjury }
}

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

    /**
     * The shorter build hold a Daniels race plan may take when its 4-week holds fall short of the race's needs:
     * Daniels' Running Formula ch. 4 and ch. 13 hold a level "at least 3 or 4 weeks" before raising it.
     */
    const val SHORT_BUILD_HOLD_WEEKS = 3

    /** Most per-session steps one build rise may add, however many runs a week (AC 47). */
    const val MAX_BUILD_RISE_STEPS = 10

    /**
     * The most a build rise may add, as a share of the week it rises from: 30% (user decision 2026-12-14). A rise is the
     * lesser of this and the per-session steps ([buildRise]); regain tiers, graded returns and recovery rebuilds are
     * exempt.
     */
    const val MAX_RISE_SHARE = 0.30

    /** Whether the generator applies [MAX_RISE_SHARE]; only a test that compares plans with main's turns it off. */
    internal var riseCapping = true

    /** Easy pace assumed for the Singles time step when no E band is known: an app default of 10:00/mi. */
    private const val DEFAULT_EASY_SEC_PER_MI = 600.0

    /** Relative slack so a level a rounding error short of a tier counts as having reached it. */
    private const val TIER_TOLERANCE = 1e-9

    /**
     * Whole rounding units ([roundingUnit]) a generated week may land under its target: each run is floored to whole
     * units, so a week falls short by under one unit, and the second unit is float headroom.
     */
    const val ROUNDING_LOSS_UNITS = 2

    private const val TENTHS_PER_UNIT = 10

    /**
     * Whole amount every generated run is sized in: a tenth of the plan's [distanceUnit] for distance, a tenth of a mile
     * or of a kilometre (QA-6), a minute for time.
     */
    fun roundingUnit(
        unit: VolumeUnit,
        distanceUnit: DistanceUnit,
    ): Double =
        when (unit) {
            VolumeUnit.DISTANCE_M -> distanceUnit.metres / TENTHS_PER_UNIT
            VolumeUnit.TIME_SEC -> SECONDS_PER_MINUTE.toDouble()
        }

    /**
     * The rounding tolerance, 0.2 mi or 2 min: how far the generator's rounding may move a week from the volume the
     * progression rule gives it ([ROUNDING_LOSS_UNITS] × [roundingUnit]). The generator builds each week within it,
     * rule 1 lets a week pass its allowed volume by no more, and the safe-build warning treats a ceiling within it of
     * the safe-ramp peak as that peak. It is a fifth of a 1 mi step and under the smallest one-step rise of a time plan's
     * week (3 runs of at least a minute each), so a real one-step rise is never inside it. It is the mile's, whatever
     * the plan's unit: a kilometre plan's tenths are smaller, so its rounding stays inside it too.
     */
    fun roundingTolerance(unit: VolumeUnit): Double = ROUNDING_LOSS_UNITS * roundingUnit(unit, DistanceUnit.MI)

    /**
     * [volume] in whole [roundingUnit]s of [unit], floored, the floor a rule that caps a run to the unit takes (SPEC AC
     * 33, 34, 51, 124): a cap that is a whole unit in exact arithmetic stays it, not one unit short.
     */
    fun wholeUnits(
        volume: Double,
        unit: VolumeUnit,
        distanceUnit: DistanceUnit,
    ): Int = VolumeMath.wholeUnits(volume, roundingUnit(unit, distanceUnit))

    /**
     * A limited day's [capSec] as the most a run that day may be, in whole [roundingUnit]s of [unit] (SPEC AC 51):
     * whole minutes, floored, or the distance at [eSlowSecPerMi], the slow edge of the plan's E band, floored to 0.1 of
     * the plan's [distanceUnit].
     */
    fun capVolume(
        capSec: Int,
        unit: VolumeUnit,
        eSlowSecPerMi: Double,
        distanceUnit: DistanceUnit,
    ): Int =
        when (unit) {
            VolumeUnit.TIME_SEC -> wholeUnits(capSec.toDouble(), unit, distanceUnit)
            VolumeUnit.DISTANCE_M -> wholeUnits(capSec / eSlowSecPerMi * METERS_PER_MILE, unit, distanceUnit)
        }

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
     * reached then rises by the build step (AC 47, 48, 50). Empty when [buildWeeks] is not positive. A plan built with
     * [buildHoldWeeks] holds each build level that long instead, but a level above [fullHoldAbove] (the past year's
     * biggest week, `NewTerritory`) still [BUILD_HOLD_WEEKS]. Each build rise is at most [MAX_RISE_SHARE] of the level
     * it rises from, but in a Post-race plan's rebuild, which is not [riseCapped].
     */
    fun levels(
        current: Double,
        established: Double?,
        runsPerWeek: Int,
        perSessionStep: Double,
        buildWeeks: Int,
        buildHoldWeeks: Int = BUILD_HOLD_WEEKS,
        fullHoldAbove: Double? = null,
        riseCapped: Boolean = true,
    ): List<Double> {
        val result = mutableListOf<Double>()
        var level = current
        var weeksAtLevel = 0
        repeat(buildWeeks) {
            val hold = if (fullHoldAbove != null && level > fullHoldAbove) BUILD_HOLD_WEEKS else buildHoldWeeks
            val allowed = allowedAfter(level, weeksAtLevel, established, runsPerWeek, perSessionStep, hold, riseCapped)
            if (allowed != level) {
                level = allowed
                weeksAtLevel = 0
            }
            result += level
            weeksAtLevel++
        }
        return result
    }

    /** Weeks [level] is held before it may rise: [REGAIN_HOLD_WEEKS] below [established], else [BUILD_HOLD_WEEKS]. */
    fun holdWeeks(
        level: Double,
        established: Double?,
        buildHoldWeeks: Int = BUILD_HOLD_WEEKS,
    ): Int = if (regaining(level, established)) REGAIN_HOLD_WEEKS else buildHoldWeeks

    /**
     * The most the next week may reach after [weeksAtLevel] weeks at [level]: [level] itself until its [holdWeeks]
     * are done, then the next level (AC 47-49). [levels] and rule 1 both step through it.
     */
    fun allowedAfter(
        level: Double,
        weeksAtLevel: Int,
        established: Double?,
        runsPerWeek: Int,
        perSessionStep: Double,
        buildHoldWeeks: Int = BUILD_HOLD_WEEKS,
        riseCapped: Boolean = true,
    ): Double =
        if (weeksAtLevel >= holdWeeks(level, established, buildHoldWeeks)) {
            nextLevel(level, established, runsPerWeek, perSessionStep, riseCapped)
        } else {
            level
        }

    /** The per-run cap plus one per-session step: no run may be longer than this (AC 56). */
    fun perRunLimit(
        recentBaseline: Double,
        earlierPlanLongest: Double,
        perSessionStep: Double,
    ): Double = maxOf(recentBaseline, earlierPlanLongest) + perSessionStep

    /**
     * The recent-run baseline: [recentLongest], but when it is absent or [floor] is set (an edited current volume),
     * at least [current] ÷ [runsPerWeek] rounded to [roundingStep] (AC 56); and always at least [minimumRun], the
     * method's shortest run, so a low current volume or a short recent run still allows runs a plan can hold.
     */
    fun baselineRun(
        recentLongest: Double?,
        current: Double,
        runsPerWeek: Int,
        floor: Boolean,
        roundingStep: Double,
        minimumRun: Double,
    ): Double {
        if (recentLongest != null && !floor) return maxOf(recentLongest, minimumRun)
        val share = (current / runsPerWeek / roundingStep).roundToInt() * roundingStep
        return maxOf(recentLongest ?: 0.0, share, minimumRun)
    }

    /**
     * Whether a race of [raceVolume] is left out of its week's volume where the ceiling is checked (the generator and
     * rule 1), and a race other than the goal race where the Daniels taper is (`shapeVolume`, which always leaves the
     * goal race out): it is longer than the athlete's [currentVolume] week, so the plan builds toward the race rather
     * than around it. Leaving it out only changes a check the race itself would fail: race week's running is held to
     * the ceiling either way. False without a current volume.
     */
    fun raceLeftOutOfVolume(
        raceVolume: Double,
        currentVolume: Double?,
    ): Boolean = currentVolume != null && raceVolume > currentVolume

    /** Whether [level] is below [established], so the level after it is a regain tier, not a build rise (AC 49). */
    fun regaining(
        level: Double,
        established: Double?,
    ): Boolean = nextTier(level, established) != null

    /**
     * The most a full week may hold after a full week of [previous] that it rises from by a build rise: [previous] plus
     * [MAX_RISE_SHARE] of it.
     */
    fun riseCap(previous: Double): Double = previous * (1 + MAX_RISE_SHARE)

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
        riseCapped: Boolean,
    ): Double =
        nextTier(previous, established)
            ?: (previous + if (riseCapped) buildRise(runsPerWeek, perSessionStep, previous) else buildRise(runsPerWeek, perSessionStep))

    /** One build rise: a [perSessionStep] per weekly run, at most [MAX_BUILD_RISE_STEPS] of them (AC 47). */
    fun buildRise(
        runsPerWeek: Int,
        perSessionStep: Double,
    ): Double = minOf(runsPerWeek, MAX_BUILD_RISE_STEPS) * perSessionStep

    /**
     * One build rise from a level of [from]: [buildRise], but no more than [MAX_RISE_SHARE] of [from]. Steps that come to
     * that share but for float rounding stay the steps, so a plan whose rises never pass it is built as before the cap.
     */
    fun buildRise(
        runsPerWeek: Int,
        perSessionStep: Double,
        from: Double,
    ): Double {
        val steps = buildRise(runsPerWeek, perSessionStep)
        val share = riseCap(from) - from
        return if (steps <= share + VolumeMath.VOLUME_EPSILON) steps else share
    }
}
