package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * A folder's workouts classified under [method], in folder order; week 0 starts on the folder start date. [paces] are
 * the plan's own paces by zone, which edits to it are written at.
 */
data class AnalysedPlan(
    val folder: FolderSnapshot,
    val method: TrainingMethod,
    val paces: Map<Zone, PaceBand>,
    val workouts: List<ClassifiedWorkout>,
    /** The bands the plan was classified against when a caller supplied them. */
    val bands: MethodBands? = null,
    /** The stored start date, null when the plan starts on its folder start (SPEC AC 136). */
    val requestedStartDate: LocalDate? = null,
    /** Whether the plan is external, not one RunningCoach generated (no [PlanIntent]), retaining the race-week fallback long run. */
    val external: Boolean = false,
    /** The unit the plan is written in: titles, steps, paces and reasons; absent records and external plans use miles (QA-6). */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    /**
     * Whether a walk's distance counts in the plan's volume ([LeafStep.volume]): true for plans predating QA-24 and
     * external plans, false for newer generated plans. Every read and edit measures it the same way (COR-1).
     */
    val walksCounted: Boolean = false,
    /** Whether calendar step labels take precedence over their pace when zoning. */
    val labelsFirst: Boolean = false,
) {
    val weekCount: Int = (workouts.maxOfOrNull { it.weekIndex } ?: -1) + 1

    /**
     * 1 when [requestedStartDate] falls after the folder start within week 0, so week 0 is a partial lead-in before
     * full week 1, else 0 (SPEC AC 134).
     */
    val leadInWeeks: Int = folder.startDate?.let { leadInWeeks(it, requestedStartDate) } ?: 0

    private val byWeek: Map<Int, List<ClassifiedWorkout>> = workouts.groupBy { it.weekIndex }

    fun week(i: Int): List<ClassifiedWorkout> = byWeek[i].orEmpty()

    /** Week [i]'s volume in the method's unit. */
    fun weekVolume(i: Int): Double = week(i).sumOf { it.volume }
}
