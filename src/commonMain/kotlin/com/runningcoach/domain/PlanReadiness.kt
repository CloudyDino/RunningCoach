package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

/**
 * How the plan the builder generated for a race fits what finishing it needs ([RacePlanFit]), and, when it falls short,
 * what would close the gap, the first that does in this order (user decisions 2026-12-08): [moreRuns], one more run a
 * week whose plan meets the needs; else a [laterRaceDate], the earliest race date on the race's weekday whose plan
 * meets them (null: none within the longest plan, [laterSearched] still true), with, when a typed ceiling below the
 * safe-ramp peak is what holds the plan back, that [limitingCeiling].
 */
data class GeneratedPlanReadiness(
    val fit: PlanFit,
    val moreRuns: Int? = null,
    val laterRaceDate: LocalDate? = null,
    val laterSearched: Boolean = false,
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
     * the form offers and the days the athlete has; a later race date only up to the longest plan.
     */
    fun assess(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): GeneratedPlanReadiness? {
        val fit = RacePlanFit.fit(plan) ?: return null
        if (fit.meets) return GeneratedPlanReadiness(fit)
        val runs = request.runsPerWeek + 1
        val days = DayOfWeek.entries.size - request.unavailableDays.size
        if (runs <= PlanRequestValidator.RUNS_PER_WEEK.last && runs <= days) {
            val more = planFor(request.copy(runsPerWeek = runs))
            if (more != null && RacePlanFit.meets(more)) return GeneratedPlanReadiness(fit, moreRuns = runs)
        }
        return GeneratedPlanReadiness(
            fit,
            laterRaceDate = laterRaceDate(request, plan),
            laterSearched = true,
            limitingCeiling = limitingCeiling(request, plan),
        )
    }

    /** [request]'s plan as the builder builds it, a blank ceiling at its default; null when it does not validate. */
    private fun planFor(request: PlanRequest): GeneratedPlan? {
        val ceiling = request.volumeCeiling ?: PlanRequestValidator.defaultCeiling(request) ?: return null
        val spec = (PlanRequestValidator.validate(request.copy(volumeCeiling = ceiling)) as? PlanValidation.Ok)?.spec ?: return null
        return PlanGenerator.generate(spec)
    }

    /** The first race date a week or more after [plan]'s, on its weekday, whose plan meets the needs; null within none. */
    private fun laterRaceDate(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): LocalDate? {
        val raceDate = plan.spec.raceDate ?: return null
        val distance = (request.goal as? PlanGoalInput.Race)?.distanceM ?: return null
        return (1..PlanRequestValidator.PLAN_WEEKS.last - plan.spec.weeks)
            .asSequence()
            .map { raceDate.plus(it, DateTimeUnit.WEEK) }
            .firstOrNull { date ->
                planFor(request.copy(goal = PlanGoalInput.Race(date, distance), startDate = plan.spec.startDate))
                    ?.let(RacePlanFit::meets) == true
            }
    }

    /** [request]'s typed ceiling when it is below [plan]'s safe-ramp peak and the plan builds up to it; else null. */
    private fun limitingCeiling(
        request: PlanRequest,
        plan: GeneratedPlan,
    ): Double? {
        val ceiling = request.volumeCeiling ?: return null
        val tolerance = ProgressionRule.roundingTolerance(plan.spec.method.volumeUnit)
        if (ceiling >= PlanGenerator.safeRampPeak(plan.spec) - tolerance) return null
        return ceiling.takeIf { RacePlanFit.peak(plan) >= it - tolerance }
    }
}
