package com.runningcoach.domain

/**
 * The levels rule 1 holds [plan] to (SPEC AC 218, 187, 219): those its [intent] stores, else those of a plan built
 * from [basis] at [runsPerWeek] over its full weeks, the basis's current volume the level before week 1; null with
 * neither, when rule 1 walks the plan's weeks instead. A revision stores the same levels it would be judged by.
 */
internal fun planLevels(
    plan: AnalysedPlan,
    intent: PlanIntent,
    basis: ProgressionBasis?,
    runsPerWeek: Int,
): WeekLevels? = planLevels(intent, basis, runsPerWeek, plan.method, plan.paces[Zone.E], plan.weekCount, plan.leadInWeeks)
