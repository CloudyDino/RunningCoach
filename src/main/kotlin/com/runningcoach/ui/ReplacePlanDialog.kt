package com.runningcoach.ui

import androidx.compose.runtime.Composable
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ConfirmDialog

/** What applying a newly generated plan does to the applied one (AC 89). */
internal const val NEW_PLAN_REPLACES = "Applying the new plan replaces it."

/** The replace prompt's last sentence when the athlete's time zone is unknown, so no old workout is deleted. */
internal const val OLD_WORKOUTS_KEPT_NO_TIMEZONE =
    "Old workouts won't be deleted because the athlete's time zone is unknown; remove them in intervals.icu."

/**
 * The replace prompt's text: the applied plan [info] names, the [consequence] of replacing it, then how many of its
 * planned workouts replacing it deletes, and from which day, or that none is deleted without the athlete's time zone.
 */
internal fun replacePlanText(
    info: ReplaceInfo,
    consequence: String,
): String {
    val from = info.deleteFrom ?: return "\"${info.currentPlanName}\" is applied. $consequence $OLD_WORKOUTS_KEPT_NO_TIMEZONE"
    val count = info.futureWorkoutEventCount
    val workouts = "$count planned ${if (count == 1) "workout" else "workouts"}"
    return "\"${info.currentPlanName}\" is applied. $consequence $workouts from ${from.format(Dates.weekdayDayMonth)} on " +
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
