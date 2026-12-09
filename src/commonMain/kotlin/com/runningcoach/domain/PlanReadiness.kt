package com.runningcoach.domain

import kotlinx.coroutines.yield
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * How the plan the builder generated for a race fits what finishing it needs ([RacePlanFit]), and, when it falls short
 * other than by a run cap ([PlanFit.capLimited]), what would close the gap, the first that does in this order (user
 * decisions 2026-12-08): [moreRuns], one more run a week whose plan meets the needs; else a [laterRaceDate], the
 * earliest race date on the race's weekday whose plan meets them (null: none within the longest plan), with, when a
 * typed ceiling below the default is what holds the plan back from a need, that [limitingCeiling].
 */
data class GeneratedPlanReadiness(
    val fit: PlanFit,
    val moreRuns: Int? = null,
    val laterRaceDate: LocalDate? = null,
    val limitingCeiling: Double? = null,
)

/** Whether the readiness note waits for a preview ([Pending]) or reads its plan's fit ([Assessed]). */
sealed interface PlanReadinessState {
    /** A preview for the inputs on screen is being built: no line may read an older plan. */
    data object Pending : PlanReadinessState

    data class Assessed(
        val readiness: GeneratedPlanReadiness,
    ) : PlanReadinessState
}

object PlanReadiness {
    /**
     * [plan], generated for [request] (its ceiling null when the field is blank, so each variant takes its own default),
     * against its race's needs; null for a plan without a race. One more run a week is tried only within the run counts
     * the form offers and the days the athlete has; a later race date only up to the longest plan. Each variant's plan is
     * generated once ([PlanRequestValidator.plan]), and the search yields between them, so it can be cancelled and leaves
     * a single-threaded UI room to draw.
     */
    suspend fun assess(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): GeneratedPlanReadiness? {
        val fit = RacePlanFit.fit(plan) ?: return null
        // A long run its run cap keeps short gains nothing from more runs, mileage or weeks.
        if (fit.meets || fit.capLimited) return GeneratedPlanReadiness(fit)
        val runs = request.runsPerWeek + 1
        val days = DayOfWeek.entries.size - request.unavailableDays.size
        if (runs <= PlanRequestValidator.RUNS_PER_WEEK.last && runs <= days) {
            yield()
            if (PlanRequestValidator.plan(request.copy(runsPerWeek = runs))?.let(RacePlanFit::meets) == true) {
                return GeneratedPlanReadiness(fit, moreRuns = runs)
            }
        }
        return GeneratedPlanReadiness(
            fit,
            laterRaceDate = laterRaceDate(request, plan),
            limitingCeiling = limitingCeiling(request, plan),
        )
    }

    /** The first race date a week or more after [plan]'s, on its weekday, whose plan meets the needs; null within none. */
    private suspend fun laterRaceDate(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): LocalDate? {
        val raceDate = plan.spec.raceDate ?: return null
        val distance = (request.goal as? PlanGoalInput.Race)?.distanceM ?: return null
        for (weeks in 1..PlanRequestValidator.PLAN_WEEKS.last - plan.spec.weeks) {
            yield()
            val date = raceDate.plus(weeks, DateTimeUnit.WEEK)
            val later = PlanRequestValidator.plan(request.copy(goal = PlanGoalInput.Race(date, distance), startDate = plan.spec.startDate))
            if (later != null && RacePlanFit.meets(later)) return date
        }
        return null
    }

    /**
     * [request]'s typed ceiling when [plan] builds up to it and the plan a blank ceiling builds, at its default (the
     * safe-ramp peak, held to new territory), is built to more and builds further toward a need [plan] misses; else null.
     */
    private suspend fun limitingCeiling(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): Double? {
        val ceiling = request.volumeCeiling ?: return null
        val tolerance = ProgressionRule.roundingTolerance(plan.spec.method.volumeUnit)
        if (RacePlanFit.peak(plan) < ceiling - tolerance) return null
        yield()
        val raised = PlanRequestValidator.plan(request.copy(volumeCeiling = null)) ?: return null
        if (ceiling >= raised.spec.volumeCeiling - tolerance) return null
        return ceiling.takeIf { RacePlanFit.buildsFurther(raised, plan) }
    }
}
