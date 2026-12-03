package com.runningcoach.ui

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SafeBuildWarning
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.formatVolume
import java.time.LocalDate

/** One row of the plan preview's Checks card: whether [name] holds, and [detail] saying why not (empty when it does). */
data class CheckRow(
    val name: String,
    val passed: Boolean,
    val detail: String,
)

/** The §6 rules that judge a plan's own shape, by number, with their Checks rows' names. */
private val RULE_CHECKS =
    listOf(
        1 to "Weekly volume within the ceiling and the safe build rate",
        2 to "Long run within its share of each week",
        3 to "Quality sessions within their zone caps",
        4 to "No interval work in the three weeks before race week",
        5 to "Volume peaks three weeks out, then falls every week",
        6 to "No more quality sessions than the week allows",
    )

/** Rules 4 and 5 hold Daniels plans only; a Singles plan would pass them by having nothing to judge. */
private val DANIELS_ONLY_RULES = setOf(4, 5)

private const val SAFE_BUILD_CHECK = "Reaches the ceiling at the safe build rate"

/** The id the preview's workouts are read under; no folder exists until the plan is created. */
private const val PREVIEW_FOLDER_ID = 0L

/**
 * The Checks card of [plan] (SPEC AC 115): the validator's safe-build check, failing with [warning]'s text when it
 * raised one, then each plan-shape rule of `RulesEngine` run on [plan] as the analysis will read it once written, as of
 * [today], failing with its first suggestion's reason.
 */
fun planChecks(
    plan: GeneratedPlan,
    warning: SafeBuildWarning?,
    today: LocalDate,
): List<CheckRow> {
    val spec = plan.spec
    val method = spec.method
    val folder = FolderSnapshot(PREVIEW_FOLDER_ID, spec.name, spec.folderStart)
    val workouts =
        plan.workouts.mapIndexed { i, w -> PlanWorkout(i + 1L, PREVIEW_FOLDER_ID, w.day, w.name, w.description, WorkoutDoc(w.steps)) }
    val analysed = WorkoutClassifier.classify(folder, workouts, method, spec.raceDate, requestedStartDate = spec.startDate)
    // No history: only the plan is judged, against the ceiling and the basis it was built with.
    val input =
        AnalysisInput(
            today = today,
            plan = analysed,
            methodKnown = true,
            runsPerWeek = spec.runsPerWeek,
            volumeCeiling = spec.volumeCeiling,
            activities = emptyList(),
            activitiesFrom = today,
            wellness = emptyList(),
            injuryReports = emptyList(),
            anchorVdot = null,
            thresholdPaceSetting = null,
            raceDate = spec.raceDate,
            completedWorkouts = emptyList(),
            rejectedFingerprints = emptySet(),
            athleteBasis = spec.basis,
            planBasis = spec.basis,
        )
    val byRule = RulesEngine.analyse(input).groupBy { it.ruleId }
    val safeBuild = CheckRow(SAFE_BUILD_CHECK, warning == null, warning?.message { formatVolume(method, it) }.orEmpty())
    val rules =
        RULE_CHECKS
            .filter { (n, _) -> method.id == MethodId.DANIELS || n !in DANIELS_ONLY_RULES }
            .map { (n, name) ->
                val first = byRule[RuleIds.rule(n)]?.firstOrNull()
                CheckRow(name, first == null, first?.reason.orEmpty())
            }
    return listOf(safeBuild) + rules
}
