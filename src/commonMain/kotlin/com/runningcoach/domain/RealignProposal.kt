package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** What a realignment writes: the plan rebuilt from its first day, or the applied plan's workouts shifted later. */
sealed interface RealignedPlan {
    data class Rebuilt(
        val plan: GeneratedPlan,
    ) : RealignedPlan

    data class Shifted(
        val plan: AnalysedPlan,
    ) : RealignedPlan
}

/**
 * A realigned plan (SPEC AC 133–148), [realigned]: rebuilt from its first day ([plan]), today, or tomorrow once today's
 * run is done, or the applied plan's workouts moved later ([shifted]), with its [intent]; null while there is none to
 * propose. [diff] compares it with the applied plan week by week, and [failingChecks] names each check it fails.
 * A Race plan races on [raceDate]; a Base or Maintenance plan offers [options], [option] the one taken. [notes] are
 * what the card says besides, [goal] the moved goal its record stores, and [layoff] rule 0's layoff it returns from.
 * [basis] is the basis it was built from and judged by, which its record stores, and [limitedSpans] the limited days
 * shifted workouts were moved around, each with its cap. Without [encodable], a workout it changes has no text Accept
 * can write, so it is advisory only. [tooHard] marks one proposed for the too-hard card, with [tooHardReason].
 */
data class RealignProposal(
    val realigned: RealignedPlan?,
    val intent: PlanIntent,
    val diff: List<PlanDiffLine>,
    val failingChecks: List<String>,
    val options: List<RealignOption>,
    val option: RealignOption?,
    val raceDate: LocalDate?,
    val notes: List<String>,
    val goal: GoalUpdate?,
    val layoff: DateStretch?,
    val basis: ProgressionBasis = (realigned as? RealignedPlan.Rebuilt)?.plan?.spec?.basis ?: ProgressionBasis(),
    val limitedSpans: List<Pair<DateStretch, Int?>> = emptyList(),
    val encodable: Boolean = true,
    val tooHard: Boolean = false,
    val tooHardReason: String? = null,
) {
    val plan: GeneratedPlan? get() = (realigned as? RealignedPlan.Rebuilt)?.plan

    val shifted: AnalysedPlan? get() = (realigned as? RealignedPlan.Shifted)?.plan

    /** Whether Accept may write it: a plan that passes every check, every workout of it written (SPEC AC 140, 145). */
    val acceptable: Boolean get() = realigned != null && failingChecks.isEmpty() && encodable
}
