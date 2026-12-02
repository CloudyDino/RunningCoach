package com.runningcoach.ui

import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.WorkoutKind

/** A plan week's training phase, as the plan preview colours it. */
enum class PlanPhase { BASE, BUILD, PEAK, TAPER }

/**
 * Each of [plan]'s weeks' phase, read from what the generator produced: BASE until the first week with a quality
 * session, PEAK for the highest-volume week (the last one when tied), TAPER for every week after it through race
 * week, BUILD otherwise. Down weeks are not a phase; the domain will flag them separately.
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
