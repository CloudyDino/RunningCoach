package com.runningcoach.ui

import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.formatVolume
import java.time.LocalDate

/** One row of the plan preview's Checks card: whether [name] holds, and [detail] saying why not (empty when it does). */
data class CheckRow(
    val name: String,
    val passed: Boolean,
    val detail: String,
)

private const val SAFE_BUILD_CHECK = "Reaches the ceiling at the safe build rate"

/**
 * The Checks card of [plan] (SPEC AC 115): the validator's safe-build check, failing with [warning]'s text when it
 * raised one, then each plan-shape rule's check ([RulesEngine.planChecks]) as of [today], failing with its first
 * finding's reason.
 */
fun checkRows(
    plan: GeneratedPlan,
    warning: SafeBuildWarning?,
    today: LocalDate,
): List<CheckRow> {
    val safeBuild = CheckRow(SAFE_BUILD_CHECK, warning == null, warning?.message { formatVolume(plan.spec.method, it) }.orEmpty())
    val rules =
        RulesEngine.planChecks(plan, today).map {
            CheckRow(checkNotNull(it.rule.checkName), it.finding == null, it.finding?.reason.orEmpty())
        }
    return listOf(safeBuild) + rules
}
