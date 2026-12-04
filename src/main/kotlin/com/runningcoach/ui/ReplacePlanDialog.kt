package com.runningcoach.ui

import androidx.compose.runtime.Composable
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ConfirmDialog

/** What applying a newly generated plan does to the applied one (AC 89). */
internal const val NEW_PLAN_REPLACES = "Applying the new plan replaces it."

/**
 * The replace prompt's text: the applied plan [info] names, with its workouts on the calendar from today, then the
 * [consequence] of replacing it.
 */
internal fun replacePlanText(
    info: ReplaceInfo,
    consequence: String,
): String =
    "\"${info.currentPlanName}\" is applied, with ${info.futureWorkoutEventCount} of its workouts on the calendar from today. $consequence"

/**
 * Asks before a plan replaces the applied one [info] names, saying the [consequence] (AC 89, SPEC AC 69): a generated
 * plan's or a revised one's. Nothing is written until [onConfirm]; [onDecline] sends nothing.
 */
@Composable
internal fun ReplacePlanDialog(
    info: ReplaceInfo,
    consequence: String,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
) {
    ConfirmDialog(
        "Replace the applied plan?",
        replacePlanText(info, consequence),
        "Replace",
        onConfirm,
        onDecline,
        confirmKind = ButtonKind.DANGER_FILLED,
    )
}
