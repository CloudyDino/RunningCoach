package com.runningcoach.domain

import kotlin.math.ceil

/** What finishing a race needs of a generated plan: its peak week and its longest run, in metres. */
data class RaceNeeds(
    val peakWeekM: Double,
    val longRunM: Double,
)

/**
 * A generated race plan of [distanceM] against its race's needs, all in the plan's [unit]: its [peak] week before the
 * taper and its [longest] run, the long run where it has one (a 3-run week labels none), against [neededPeak] and
 * [neededLongRun]. Each is met once it reaches the need to within [tolerance], half the plan's rounding unit, so a
 * figure shown as the need, 10.0 mi, meets it. [paceMaxRun] is, for a Daniels plan, the longest run Daniels allows a
 * 40+ mi week in metres (150 minutes at the slow end of its E band); null for another method. [runCap] is the longest run
 * the plan's own Upper weeks hold ([PlanIntent.danielsMaxRun]; null with none), which is longer than [paceMaxRun]
 * only where holding the [currentVolume] over [runsPerWeek] runs needs it ([capWaived]). [freeDays] is the weekdays not
 * marked unavailable, the most runs a week the plan could take.
 */
data class PlanFit(
    val distanceM: Double,
    val unit: VolumeUnit,
    val peak: Double,
    val longest: Double,
    val neededPeak: Double,
    val neededLongRun: Double,
    val tolerance: Double,
    val paceMaxRun: Double? = null,
    val runCap: Double? = null,
    val currentVolume: Double = 0.0,
    val runsPerWeek: Int = 0,
    val freeDays: Int = 7,
) {
    val peakMet: Boolean get() = peak >= neededPeak - tolerance
    val longRunMet: Boolean get() = longest >= neededLongRun - tolerance
    val meets: Boolean get() = peakMet && longRunMet

    /**
     * Whether a run cap is what keeps the long run short of its need (user decision 2026-12-09): the plan's [runCap] is
     * under the need, so no more mileage, runs or weeks would lengthen the long run to it, wherever the long run is now.
     */
    val capLimited: Boolean
        get() = !longRunMet && runCap != null && runCap < neededLongRun - tolerance

    /** The long run the plan can aim for: its need, or, where its [runCap] keeps it short ([capLimited]), that cap. */
    val longRunTarget: Double get() = if (capLimited) minOf(neededLongRun, checkNotNull(runCap)) else neededLongRun

    /** Whether the plan's long run falls short of its [longRunTarget]. */
    val longRunTargetMissed: Boolean get() = longest < longRunTarget - tolerance

    /** Whether the plan's runs go past Daniels' 150 minutes to hold the current volume ([runCap] past [paceMaxRun]). */
    val capWaived: Boolean get() = runCap != null && paceMaxRun != null && runCap > paceMaxRun + tolerance

    /** The fewest runs a week that would hold the current volume within Daniels' 150 minutes each; null without the cap. */
    val runsWithinCap: Int? get() = paceMaxRun?.let { ceil(currentVolume / it - VolumeMath.UNIT_SLACK).toInt() }
}

/**
 * Whether a generated race plan builds to what finishing its race needs (user decision 2026-12-08: race readiness judges
 * the generated plan). The needs, peak week and long run, are app defaults from user decision 2026-12-09, all in
 * [NEEDS_MILES]: the mile's and the 5K's 12 mi and 4 mi (Hudson, Run Faster ch. 12, the level-1 5K plan's week 1,
 * already the 5K's base threshold); the 10K's 20 mi and 6 mi (app default: a long run near the race distance); the
 * 15K's and the half's 30 mi and 10 mi (Humphrey, Hansons Half-Marathon Method ch. 4, Table 4.4, Just Finish); the
 * marathon's 40 mi (Daniels' Running Formula ch. 16, Table 16.3, the lowest-mileage marathon plan) and 16 mi (user
 * decision). A time-based plan's needs are those distances at the middle of its E band (app default). They judge only
 * the generated plan; the completion check's weeks needed ([RaceReadiness.completionWeeks]) are unchanged.
 */
object RacePlanFit {
    // Each distance band's peak week and long run in miles: the one table every plan-fit judgement reads.
    private val NEEDS_MILES =
        mapOf(
            DistanceBand.UP_TO_5K to (12 to 4),
            DistanceBand.TEN_K to (20 to 6),
            DistanceBand.FIFTEEN_K to (30 to 10),
            DistanceBand.HALF_MARATHON to (30 to 10),
            DistanceBand.MARATHON to (40 to 16),
        )

    /** A [distanceM] race's needs; the mile takes the 5K's and the 15K the half's. */
    fun needs(distanceM: Double): RaceNeeds {
        val (peak, long) = NEEDS_MILES.getValue(DistanceBand.of(distanceM))
        return RaceNeeds(peak * METERS_PER_MILE, long * METERS_PER_MILE)
    }

    /** [plan]'s peak: its largest week before the taper, the lead-in left out, in its method's unit. */
    fun peak(plan: GeneratedPlan): Double =
        plan.weeks
            .filter { it.phase == PlanPhaseName.BASE || it.phase == PlanPhaseName.BUILD || it.phase == PlanPhaseName.PEAK }
            .maxOfOrNull { it.volume } ?: 0.0

    /** [plan]'s longest long run, else, with none labelled, its longest run of any kind but a race. */
    fun longest(plan: GeneratedPlan): Double =
        plan.workouts.filter { it.kind == WorkoutKind.LONG }.maxOfOrNull { it.volume }
            ?: plan.workouts.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume }
            ?: 0.0

    /** [plan] against its race's needs; null for a plan without a race. */
    fun fit(plan: GeneratedPlan): PlanFit? {
        val race = plan.spec.goal as? PlanGoal.Race ?: return null
        val needs = needs(race.distanceM)
        val method = plan.spec.method
        val unit = method.volumeUnit
        val inUnit = { metres: Double ->
            when (unit) {
                VolumeUnit.DISTANCE_M -> metres
                VolumeUnit.TIME_SEC -> metres / METERS_PER_MILE * plan.bands.e.midSecPerMi
            }
        }
        return PlanFit(
            distanceM = race.distanceM,
            unit = unit,
            peak = peak(plan),
            longest = longest(plan),
            neededPeak = inUnit(needs.peakWeekM),
            neededLongRun = inUnit(needs.longRunM),
            tolerance = ProgressionRule.roundingUnit(unit, plan.spec.distanceUnit) / 2,
            paceMaxRun = if (method.id == MethodId.DANIELS) DanielsBands.paceMaxRun(plan.bands.e.slowSecPerMi) else null,
            runCap = plan.intent.danielsMaxRun.takeIf { method.id == MethodId.DANIELS },
            currentVolume = plan.spec.currentVolume,
            runsPerWeek = plan.spec.runsPerWeek,
            freeDays = kotlinx.datetime.DayOfWeek.entries.size - plan.spec.unavailableDays.size,
        )
    }

    /** Whether [plan] meets its race's needs; a plan without a race has none to meet. */
    fun meets(plan: GeneratedPlan): Boolean = fit(plan)?.meets ?: true

    /**
     * Whether [plan] builds further than [than] toward a need [than] misses: a larger peak where its peak falls short, or
     * a longer longest run where its long run falls short of what it can reach ([PlanFit.longRunTarget], the run cap
     * where that is under the need). A gain on a need already met, or on none, is no reason to change.
     */
    fun buildsFurther(
        plan: GeneratedPlan,
        than: GeneratedPlan,
    ): Boolean {
        val fit = fit(than) ?: return false
        val tolerance = fit.tolerance
        return (!fit.peakMet && peak(plan) > fit.peak + tolerance) || (fit.longRunTargetMissed && longest(plan) > fit.longest + tolerance)
    }
}
