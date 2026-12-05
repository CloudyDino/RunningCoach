package com.runningcoach.ui

import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.NewTerritory
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatVolume
import java.time.LocalDate

/** One row of the plan preview's Checks card: whether [name] holds, and [detail] saying why not (empty when it does). */
data class CheckRow(
    val name: String,
    val passed: Boolean,
    val detail: String,
)

private const val SAFE_BUILD_CHECK = "Reaches the ceiling at the safe build rate"
private val NEW_TERRITORY_CAP_CHECK = "Plan peak within ${formatDecimal(NewTerritory.CAP_FACTOR)} × your biggest week of the past year"
private val NEW_TERRITORY_HOLD_CHECK =
    "Each level above your biggest week of the past year held ${ProgressionRule.BUILD_HOLD_WEEKS} weeks"

/**
 * The Checks card of [plan] (SPEC AC 115): the validator's safe-build check, failing with [warning]'s text when it
 * raised one; for a plan held to the athlete's biggest week ([NewTerritory.peakWeek]), the new-territory cap, failing
 * with its notice, and the new-territory hold, failing at the week that rises too soon; then each plan-shape rule's
 * check ([RulesEngine.planChecks]) as of [today], failing with its first finding's reason.
 */
fun checkRows(
    plan: GeneratedPlan,
    warning: SafeBuildWarning?,
    today: LocalDate,
): List<CheckRow> {
    val volume = { v: Double -> formatVolume(plan.spec.method, v, plan.spec.distanceUnit) }
    val safeBuild = CheckRow(SAFE_BUILD_CHECK, warning == null, warning?.message(volume).orEmpty())
    val newTerritory =
        if (NewTerritory.peakWeek(plan.spec) == null) {
            emptyList()
        } else {
            val capped = NewTerritory.warning(plan)
            val shortHold =
                NewTerritory.shortHoldWeek(plan)?.let {
                    "Week $it rises before its level above your biggest week is held ${ProgressionRule.BUILD_HOLD_WEEKS} weeks."
                }
            listOf(
                CheckRow(NEW_TERRITORY_CAP_CHECK, capped == null, capped?.message(volume).orEmpty()),
                CheckRow(NEW_TERRITORY_HOLD_CHECK, shortHold == null, shortHold.orEmpty()),
            )
        }
    val rules =
        RulesEngine.planChecks(plan, today).map {
            CheckRow(it.name, it.finding == null, it.finding?.reason.orEmpty())
        }
    return listOf(safeBuild) + newTerritory + rules
}
