package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.runningcoach.app.DeletePreview
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.WorkoutDeleteService
import com.runningcoach.domain.VerificationReport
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
import kotlinx.datetime.toJavaLocalDate

/** The drawer's action that opens a workout's delete check (availability SPEC AC 78). */
internal const val DELETE_WORKOUT = "Delete workout"

/** What the delete check says the deletion does (availability request, 2026-12-06). */
internal const val DELETE_EFFECT = "Deletes it from your calendar and the plan. Can't be undone."

/** The check's line when the plan without the workout breaks no rule it kept (AC 90). */
internal const val NO_RULE_PROBLEMS = "No rule problems."

/** What the drawer says once the workout was deleted and read back gone (AC 104). */
internal const val WORKOUT_DELETED = "Workout deleted."

/** What the drawer says when the confirmation found the check out of date, which it shows checked again (AC 95). */
internal const val STALE_DELETE = "This changed since you looked; check it again."

/** What a change says while another write for the athlete runs (AC 99). */
internal const val CHANGE_BUSY = "Another change is being saved; try again."

/** The deletion's line once a read-back check failed, naming the failing checks (AC 104). */
internal fun checkFailed(report: VerificationReport): String = "Deleted, but the check failed: ${report.failing.joinToString { it.name }}."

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

/** The action of a deletion whose outcome is not known, which reads intervals.icu again to find out (COR-1). */
internal const val CHECK_AGAIN = "Check again"

/**
 * The drawer's deletion of its workout (availability SPEC AC 78–105), as [holder] keeps it in [delete]: "Delete
 * workout", enabled or with why not; the check and its confirmation; then what the last check or confirmation said.
 */
@Composable
internal fun DeleteSection(
    delete: DeleteState,
    holder: CalendarHolder,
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
    holder: CalendarHolder,
) {
    val check = preview.check
    Cap("Delete")
    Text("${preview.title}, ${preview.date.toJavaLocalDate().format(Dates.weekdayDayMonth)}", style = MaterialTheme.typography.bodyMedium)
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
    holder: CalendarHolder,
) {
    Notice(unfinishedLine(unfinished), tone = Tone.ATTENTION) {
        if (unfinished.pending) {
            AppButton(CHECK_AGAIN, { holder.checkDeletes() }, enabled = !retrying, busy = retrying)
        } else {
            AppButton("Retry", { holder.retryDelete(unfinished.workoutId) }, enabled = !retrying && !unfinished.past, busy = retrying)
        }
    }
}
