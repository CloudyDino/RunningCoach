package com.runningcoach.ui

import androidx.compose.runtime.Composable
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ConfirmDialog

/** What applying a newly generated plan does to the applied one (AC 89). */
internal const val NEW_PLAN_REPLACES = "Applying the new plan replaces it."

/**
 * The replace prompt's text: the applied plan [info] names, the [consequence] of replacing it, then how many of its
 * planned workouts replacing it deletes, and from which day.
 */
internal fun replacePlanText(
    info: ReplaceInfo,
    consequence: String,
): String {
    val count = info.futureWorkoutEventCount
    val workouts = "$count planned ${if (count == 1) "workout" else "workouts"}"
    return "\"${info.currentPlanName}\" is applied. $consequence $workouts from ${info.deleteFrom.format(Dates.weekdayDayMonth)} on " +
        "will be deleted from intervals.icu."
}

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
