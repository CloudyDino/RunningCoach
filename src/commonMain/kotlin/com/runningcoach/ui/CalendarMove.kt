package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.format

/**
 * The drawer's move of its workout (move SPEC AC 1–29, 65–74, 115–117), as [holder] keeps it in [move]: "Move to…",
 * enabled or with why not; its date picker; the preview; then what the last preview or save said.
 */
@Composable
internal fun MoveSection(
    move: MoveState,
    holder: CalendarEditActions,
) {
    Hairline()
    val preview = move.preview
    when {
        preview != null -> MovePreviewView(move, preview, holder)
        move.checking -> Muted("Checking the move…")
        move.picking ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                DateField(
                    MOVE_DATE_LABEL,
                    null,
                    { holder.chooseMoveDate(it) },
                    move::selectable,
                    help = "${move.first.format(Dates.weekdayDayMonth)} to ${move.last.format(Dates.weekdayDayMonth)}",
                    refusal = { move.refusal(it, holder.state.value.today) },
                    // On a phone "Move to…" opens the date picker at once.
                    openPicker = windowClass.compact,
                )
                AppButton("Cancel", holder::cancelMove, kind = ButtonKind.GHOST)
            }
        else -> {
            val status = move.status
            AppButton(MOVE_TO, holder::openMovePicker, enabled = status == MoveEntryStatus.Enabled, icon = AppIcons.Calendar)
            when (status) {
                is MoveEntryStatus.Disabled -> Muted(status.reason)
                is MoveEntryStatus.Failure -> ErrorText(status.message)
                MoveEntryStatus.Enabled, null -> Unit
            }
        }
    }
    move.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    move.error?.let { Notice(it, tone = Tone.DANGER) }
    if (move.verified) Receipt(MOVED_AND_VERIFIED, null)
    move.report?.let { VerificationReportView(it) }
}

/**
 * A move's [preview] (move SPEC AC 22–29, 65–67): each session with its dates, each week's volume before and after, the
 * hard blocks, the violations, each with its reason, and with no hard block "Accept deviation" and its reason; Save and
 * Cancel.
 */
@Composable
private fun MovePreviewView(
    move: MoveState,
    preview: MovePreview,
    holder: CalendarEditActions,
) {
    val check = preview.check
    val units = LocalUnits.current
    Cap(if (check.changes.size > 1) "Swap" else "Move")
    check.changes.forEach { Text(moveLine(it), style = MaterialTheme.typography.bodyMedium) }
    preview.lapsing.forEach { Notice(PlanDeviations.lapsedNote(it), tone = Tone.ATTENTION) }
    check.resultingPlan
        ?.method
        ?.volumeUnit
        ?.let { unit -> check.weekVolumes.forEach { Muted(weekVolumeLine(it, unit, units)) } }
    check.hardBlocks.forEach { Notice(it, tone = Tone.DANGER, icon = AppIcons.Warning) }
    check.violations.forEach { ViolationRow(it) }
    if (check.hardBlocks.isEmpty() && check.violations.isEmpty()) Text(NO_RULE_CONFLICTS, style = MaterialTheme.typography.bodyMedium)
    if (check.hardBlocks.isEmpty() && check.violations.isNotEmpty()) {
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(move.accepted, enabled = !move.saving, role = Role.Checkbox, onValueChange = holder::setDeviationAccepted),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Checkbox(
                checked = move.accepted,
                onCheckedChange = null,
                enabled = !move.saving,
                colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.primary),
            )
            Text(ACCEPT_DEVIATION, style = MaterialTheme.typography.bodyMedium)
        }
        Field(
            DEVIATION_REASON,
            move.reason,
            holder::setDeviationReason,
            help = "Why this move is right for you (${move.reason.length} of ${PlanDeviations.MAX_REASON_LENGTH})",
            error = REASON_TOO_LONG.takeIf { move.reasonTooLong },
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        AppButton("Save", { holder.saveMove() }, kind = ButtonKind.PRIMARY, enabled = move.canSave, busy = move.saving)
        AppButton("Cancel", holder::cancelMove, kind = ButtonKind.GHOST, enabled = !move.saving)
    }
}
