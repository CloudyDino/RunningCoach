package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.runningcoach.app.DeletePreview
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.format

/**
 * The page's line for [unfinished]: a deleted workout its plan folder still holds (SPEC-5), and why Retry is off once its
 * date has passed (RR-3), or one whose deletion may not have gone through, which stays in the plan meanwhile (COR-1).
 */
internal fun unfinishedLine(unfinished: UnfinishedDelete): String {
    val workout = "${unfinished.title}, ${unfinished.date.format(Dates.weekdayDayMonth)}"
    return when {
        unfinished.pending -> "Couldn't tell whether $workout was deleted; it stays in the plan until checked."
        unfinished.past -> "$workout, is still in the plan folder. ${WorkoutDeleteService.LEFTOVER_PAST}"
        else -> "$workout, was removed from your calendar but is still in the plan folder."
    }
}

/**
 * The drawer's deletion of its workout (availability SPEC AC 78–105), as [holder] keeps it in [delete]: "Delete
 * workout", enabled or with why not; the check and its confirmation; then what the last check or confirmation said.
 */
@Composable
internal fun DeleteSection(
    delete: DeleteState,
    holder: CalendarEditActions,
) {
    Hairline()
    val preview = delete.preview
    when {
        preview != null -> DeleteCheckView(delete, preview, holder)
        delete.checking -> Muted("Checking the deletion…")
        delete.outcome != null -> Unit
        else -> {
            val status = delete.status
            AppButton(DELETE_WORKOUT, { holder.openDeleteCheck() }, kind = ButtonKind.DANGER, enabled = status == MoveEntryStatus.Enabled)
            when (status) {
                is MoveEntryStatus.Disabled -> Muted(status.reason)
                is MoveEntryStatus.Failure -> ErrorText(status.message)
                MoveEntryStatus.Enabled, null -> Unit
            }
        }
    }
    delete.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    delete.error?.let { Notice(it, tone = Tone.DANGER) }
    delete.outcome?.let { if (delete.verified) Receipt(it, null) else Notice(it, tone = Tone.ATTENTION) }
}

/**
 * A deletion's check (AC 88–91): the workout and its date, what deleting does, its week's planned volume with and
 * without it, any hard block and each rule problem it leaves, then Delete, enabled whatever the problems, and Cancel.
 */
@Composable
private fun DeleteCheckView(
    delete: DeleteState,
    preview: DeletePreview,
    holder: CalendarEditActions,
) {
    val check = preview.check
    Cap("Delete")
    Text("${preview.title}, ${preview.date.format(Dates.weekdayDayMonth)}", style = MaterialTheme.typography.bodyMedium)
    Muted(DELETE_EFFECT)
    check.weekVolume?.let { Muted(weekVolumeLine(it, check.volumeUnit, LocalUnits.current)) }
    check.hardBlocks.forEach { Notice(it, tone = Tone.DANGER, icon = AppIcons.Warning) }
    check.violations.forEach { ViolationRow(it) }
    if (check.violations.isEmpty()) Text(NO_RULE_PROBLEMS, style = MaterialTheme.typography.bodyMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        AppButton(
            "Delete",
            { holder.confirmDelete() },
            kind = ButtonKind.DANGER_FILLED,
            enabled = check.hardBlocks.isEmpty() && !delete.deleting,
            busy = delete.deleting,
        )
        AppButton("Cancel", holder::cancelDelete, kind = ButtonKind.GHOST, enabled = !delete.deleting)
    }
}

/**
 * The page's notice of [unfinished] with its Retry, which removes it from the plan folder again (SPEC-5), or, while its
 * outcome is not known, Check again (COR-1).
 */
@Composable
internal fun UnfinishedDeleteNotice(
    unfinished: UnfinishedDelete,
    retrying: Boolean,
    holder: CalendarEditActions,
) {
    Notice(unfinishedLine(unfinished), tone = Tone.ATTENTION) {
        if (unfinished.pending) {
            AppButton(CHECK_AGAIN, { holder.checkDeletes() }, enabled = !retrying, busy = retrying)
        } else {
            AppButton("Retry", { holder.retryDelete(unfinished.workoutId) }, enabled = !retrying && !unfinished.past, busy = retrying)
        }
    }
}
