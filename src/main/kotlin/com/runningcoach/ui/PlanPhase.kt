package com.runningcoach.ui

import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.WorkoutKind

/** A plan week's training phase, as the plan preview colours it. */
enum class PlanPhase { BASE, BUILD, PEAK, TAPER }

/**
 * Each of [plan]'s weeks' phase as the preview's bars show it (SPEC AC 116): the generator's own phase of each week, a
 * lead-in taking BASE; [planPhases]' heuristic only for a plan without weeks, which the app did not generate.
 */
fun phasesFor(plan: GeneratedPlan): List<PlanPhase> {
    if (plan.weeks.isEmpty()) return planPhases(plan)
    return plan.weeks.map { week ->
        when (week.phase) {
            null, PlanPhaseName.BASE -> PlanPhase.BASE
            PlanPhaseName.BUILD -> PlanPhase.BUILD
            PlanPhaseName.PEAK -> PlanPhase.PEAK
            PlanPhaseName.TAPER -> PlanPhase.TAPER
        }
    }
}

/**
 * Each of [plan]'s weeks' phase, guessed from its workouts: BASE until the first week with a quality
 * session, PEAK for the highest-volume week (the last one when tied), TAPER for every week after it through race
 * week, BUILD otherwise.
 */
fun planPhases(plan: GeneratedPlan): List<PlanPhase> {
    val weeks = 0 until plan.spec.weeks
    if (weeks.isEmpty()) return emptyList()
    val volumes = weeks.map(plan::weekVolumeExcludingRace)
    val peak = volumes.indices.last { volumes[it] == volumes.max() }
    val firstQuality =
        plan.workouts
            .filter { it.kind == WorkoutKind.QUALITY }
            .minOfOrNull { it.weekIndex } ?: peak
    return weeks.map { i ->
        when {
            i > peak -> PlanPhase.TAPER
            i == peak -> PlanPhase.PEAK
            i < firstQuality -> PlanPhase.BASE
            else -> PlanPhase.BUILD
        }
    }
}
