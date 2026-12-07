package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * One plan-shape rule's verdict on a plan: [finding] is its first suggestion, null when the plan passes it; [name] is
 * the check's name on that plan ([Rule.checkName]).
 */
data class RuleCheck(
    val rule: Rule,
    val finding: Suggestion?,
    val name: String,
)

/**
 * One finding of a plan-shape [rule] (`RulesEngine.planFindings`): the Monday of the week it is in, null for a finding on
 * the plan as a whole (rule 5's peak and taper).
 */
data class PlanFinding(
    val rule: Rule,
    val weekMonday: LocalDate?,
)

/**
 * What a [PlanFinding]'s suggestions say beyond its rule and week: the [workouts] they are about, workout id to date,
 * and the [problems] they name (`RuleDraft.problem`), in the order found; none where the rule's [Rule.violation] says it;
 * and their [reasons], the figures behind them, distinct, in the order found (QA-22).
 */
data class FindingDetail(
    val workouts: Map<Long, LocalDate>,
    val problems: Set<String>,
    val reasons: List<String> = emptyList(),
)
