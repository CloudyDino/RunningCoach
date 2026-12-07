package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** The plan builder's non-blocking notes, each shown as it is. */
object PlanNotes {
    /** An UNAVAILABLE [span] covering a Race plan's race day, which stays on race day (SPEC AC 26, 27, 211). */
    fun raceDayInside(span: CalendarSpan): String =
        "Race day is inside ${span.noteName} (${span.first.toJavaLocalDate().format(
            DAY_MONTH,
        )} – ${span.last.toJavaLocalDate().format(DAY_MONTH)}); the race stays on race day."

    /**
     * The race-day note for a Race plan racing on [raceDate]: [raceDayInside] the first UNAVAILABLE span of [spans]
     * covering it, the plan builder's and the Realign card's (SPEC AC 211, 230); null when none does.
     */
    fun raceDayNote(
        spans: List<CalendarSpan>,
        raceDate: LocalDate,
    ): String? =
        EventSpans
            .covering(spans, raceDate.toKotlinLocalDate())
            .firstOrNull { it.effectiveAvailability == Availability.UNAVAILABLE }
            ?.let(::raceDayInside)

    /**
     * The note when [plan], a Race or Base plan, starts its long runs below the runner's recent longest run (QA-27): the
     * generator starts conservatively, from the per-run baseline, and builds up, so full week 1's longest run may be well
     * under the longest of the last 4 weeks. Null when it is not, by more than the rounding tolerance, or the basis has no
     * recent longest run. The figure reads by [format].
     */
    fun longRunStart(
        plan: GeneratedPlan,
        format: (Double) -> String,
    ): String? {
        if (plan.intent.planType != PlanType.RACE && plan.intent.planType != PlanType.BASE) return null
        val recent = plan.spec.basis.recentLongestRun ?: return null
        val week1 = plan.weeks.firstOrNull { it.fullWeek == 1 }?.index ?: return null
        val longest = plan.workouts.filter { it.weekIndex == week1 && it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume } ?: return null
        if (longest >= recent - ProgressionRule.roundingTolerance(plan.spec.method.volumeUnit)) return null
        return "Long runs start below your recent ${format(recent)} and build up."
    }

    /** The hand-off notice after a recovery whose last day is [lastRecoveryDay] (SPEC AC 130). */
    fun handOff(lastRecoveryDay: LocalDate): String =
        "Your recovery runs to ${lastRecoveryDay.format(DAY_MONTH)}. Continue with a new plan from then."
}
