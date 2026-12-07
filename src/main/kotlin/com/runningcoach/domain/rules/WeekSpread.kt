package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind

/** One workout an over-limit week's card changes: [run] to [steps], [cut] less volume in the plan's unit. */
internal class WeekCut(
    val run: ClassifiedWorkout,
    val steps: List<StepNode>,
    val cut: Double,
)

/** Why a run was cut before the week's easy runs: to keep a long run within its [SHARE] of the week, or to its [PER_RUN] limit. */
internal enum class FirstCut { SHARE, PER_RUN }

/**
 * How rule 1 spreads an over-limit week's excess over its runs ([WeekSpreads.spread]): the [cuts] it makes, what they
 * [left] over (0 once within the rounding tolerance), how many of the week's runs from today have no steps to edit
 * ([unreadable]), the [easyFloor] no easy run is cut below, why any run was cut before the easy runs ([first]), and
 * whether a long run kept more than its easy floor because a later week's run steps up from it ([chainHeld]).
 */
internal class WeekSpread(
    val cuts: List<WeekCut>,
    val left: Double,
    val unreadable: Int,
    val easyFloor: Double,
    val first: Set<FirstCut>,
    val chainHeld: Boolean = false,
)

/**
 * [volume] in [method]'s unit as a reason states it, to a tenth of the plan's [unit] or a whole minute, so the figures a
 * card shows add up as shown.
 */
internal fun shownVolume(
    method: TrainingMethod,
    unit: DistanceUnit,
    volume: Double,
): Double =
    when (method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> Math.round(volume / unit.metres * TENTHS) * unit.metres / TENTHS
        VolumeUnit.TIME_SEC -> Math.round(volume / SECONDS_PER_MINUTE) * SECONDS_PER_MINUTE.toDouble()
    }

private const val TENTHS = 10.0

/** Rule 1's spread of an over-limit week's excess over its runs (DOMAIN "§6 rule 1"). */
internal object WeekSpreads {
    /** The shortest an easy run is cut to, in miles for a mile plan: app default (no book source). */
    const val EASY_FLOOR_MI = 2.0

    /** The shortest an easy run is cut to, in kilometres for a kilometre plan: app default (no book source). */
    const val EASY_FLOOR_KM = 3.0

    /**
     * The shortest an easy run is cut to in [method]'s unit, for a plan written in [unit]: [EASY_FLOOR_MI] or
     * [EASY_FLOOR_KM], never below the method's shortest easy run; a time plan's is that shortest run.
     */
    fun easyFloor(
        method: TrainingMethod,
        unit: DistanceUnit,
    ): Double =
        when (method.volumeUnit) {
            VolumeUnit.DISTANCE_M ->
                maxOf(method.easyRunMinimum, if (unit == DistanceUnit.KM) EASY_FLOOR_KM * unit.metres else EASY_FLOOR_MI * unit.metres)
            VolumeUnit.TIME_SEC -> method.easyRunMinimum
        }

    /**
     * [excess] spread over week [i] of [plan], held to [limit], from today and never on a workout the rules do not edit:
     * first what a run must lose anyway ([mustCut], and a long run over the method's share of [limit] when [shareBinds]),
     * then the easy runs, in proportion to their size and none below [easyFloor]; then the long runs, none below
     * [longFloor]; then the sessions, each keeping its non-easy steps and the method's shortest run of easy running. Each
     * run loses only its top-level easy running ([shortened]); so a run with none, or whose steps cannot be read, is
     * never cut. Races are never cut.
     */
    fun spread(
        input: AnalysisInput,
        plan: AnalysedPlan,
        i: Int,
        excess: Double,
        limit: Double,
        shareBinds: Boolean,
        mustCut: (ClassifiedWorkout) -> Double,
        longFloor: (ClassifiedWorkout) -> Double,
    ): WeekSpread {
        val method = plan.method
        val runs =
            plan.week(i).filter { it.kind != WorkoutKind.RACE && it.date >= input.today && it.workout.id !in input.fixedWorkoutIds }
        val editable = runs.filter { it.workout.doc != null }
        val steps = { r: ClassifiedWorkout -> checkNotNull(r.workout.doc).steps }
        val easyFloor = easyFloor(method, plan.distanceUnit)
        val floors =
            editable.associateWith { r ->
                val easy = easyVolume(plan, steps(r))
                val kept = r.volume - easy
                when (r.kind) {
                    WorkoutKind.EASY -> maxOf(easyFloor, kept)
                    WorkoutKind.LONG -> maxOf(easyFloor, kept, longFloor(r))
                    else -> kept + minOf(easy, method.easyRunMinimum)
                }
            }
        val targets = editable.associateWith { it.volume }.toMutableMap()
        var remaining = excess
        val first = mutableSetOf<FirstCut>()
        editable.forEach { r ->
            val share = if (shareBinds && r.kind == WorkoutKind.LONG) r.volume - method.longRunMaxShare * limit else 0.0
            val perRun = mustCut(r)
            val take = minOf(maxOf(perRun, share), r.volume - floors.getValue(r))
            if (take > VOLUME_EPSILON) {
                targets[r] = r.volume - take
                remaining -= take
                if (share > VOLUME_EPSILON) first += FirstCut.SHARE
                if (perRun > VOLUME_EPSILON) first += FirstCut.PER_RUN
            }
        }
        for (kind in listOf(WorkoutKind.EASY, WorkoutKind.LONG, WorkoutKind.QUALITY)) {
            if (remaining <= VOLUME_EPSILON) break
            val group = editable.filter { it.kind == kind }
            val filled = waterFill(group, targets, remaining, floors)
            remaining -= group.sumOf { targets.getValue(it) - filled.getValue(it) }
            targets.putAll(filled)
        }
        val unit = ProgressionRule.roundingUnit(method.volumeUnit, plan.distanceUnit)
        val cuts =
            editable.mapNotNull { r ->
                val reduction = r.volume - targets.getValue(r)
                if (reduction <= VOLUME_EPSILON) return@mapNotNull null
                // The edit rounds what a run keeps down to a whole unit; a run that would land under its floor so gives up a
                // unit less.
                val edited =
                    listOf(reduction, reduction - unit)
                        .filter { it > VOLUME_EPSILON }
                        .firstNotNullOfOrNull { cut ->
                            shortened(plan, r, steps(r), cut)?.takeIf {
                                workoutVolume(plan, r, it) >= floors.getValue(r) - VOLUME_EPSILON || cut < reduction
                            }
                        } ?: return@mapNotNull null
                val cut = r.volume - workoutVolume(plan, r, edited)
                if (cut > VOLUME_EPSILON) WeekCut(r, edited, cut) else null
            }
        val left = excess - cuts.sumOf { it.cut }
        val chainHeld =
            editable.any { r ->
                r.kind == WorkoutKind.LONG &&
                    longFloor(r) > maxOf(easyFloor, r.volume - easyVolume(plan, steps(r))) + VOLUME_EPSILON &&
                    targets.getValue(r) <= floors.getValue(r) + VOLUME_EPSILON
            }
        val tolerance = ProgressionRule.roundingTolerance(method.volumeUnit)
        return WeekSpread(
            cuts = cuts,
            left = if (left > tolerance + VOLUME_EPSILON) left else 0.0,
            unreadable = runs.size - editable.size,
            easyFloor = easyFloor,
            first = first,
            chainHeld = chainHeld,
        )
    }

    /**
     * Each of [runs]' volume after taking [excess] off them from [start] in proportion to their size, a run that would
     * fall below its floor in [floors] stopping there and the rest sharing what it could not take.
     */
    private fun waterFill(
        runs: List<ClassifiedWorkout>,
        start: Map<ClassifiedWorkout, Double>,
        excess: Double,
        floors: Map<ClassifiedWorkout, Double>,
    ): Map<ClassifiedWorkout, Double> {
        val targets = runs.associateWith { start.getValue(it) }.toMutableMap()
        var remaining = excess
        var active = runs.filter { targets.getValue(it) > floors.getValue(it) + VOLUME_EPSILON }
        while (remaining > VOLUME_EPSILON && active.isNotEmpty()) {
            val total = active.sumOf { targets.getValue(it) }
            val share = remaining / total
            val floored = active.filter { targets.getValue(it) * (1 - share) < floors.getValue(it) }
            if (floored.isEmpty()) {
                active.forEach { targets[it] = targets.getValue(it) * (1 - share) }
                remaining = 0.0
            } else {
                floored.forEach {
                    remaining -= targets.getValue(it) - floors.getValue(it)
                    targets[it] = floors.getValue(it)
                }
                active = active - floored.toSet()
            }
        }
        return targets
    }
}
