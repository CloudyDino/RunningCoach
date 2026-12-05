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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.app.MovePreview
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.MoveChange
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.formatMinutes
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
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import java.time.LocalDate

/** The drawer's action that opens the move's date picker (move SPEC AC 1). */
internal const val MOVE_TO = "Move to…"

/** The date picker's label. */
internal const val MOVE_DATE_LABEL = "Move to"

/** A preview's line when the move breaks no rule (move SPEC AC 26). */
internal const val NO_RULE_CONFLICTS = "No rule conflicts"

/** The control that accepts a preview's violations (move SPEC AC 65). */
internal const val ACCEPT_DEVIATION = "Accept deviation"

/** The deviation's reason field. */
internal const val DEVIATION_REASON = "Reason"

/** The reason field's hint when an edit, a paste among them, would take it past its length, so it was not taken (AC 66). */
internal const val REASON_TOO_LONG = "That would make the reason longer than ${PlanDeviations.MAX_REASON_LENGTH} characters."

/** What the drawer says once a move was written and read back as written (move SPEC AC 115). */
internal const val MOVED_AND_VERIFIED = "Moved and verified."

/** [change] as a preview lists it: the session's title and its dates, `Easy 5 mi: Thu 10 Dec → Sat 12 Dec` (move SPEC AC 22, 23). */
internal fun moveLine(change: MoveChange): String =
    "${change.title}: ${change.from.format(Dates.weekdayDayMonth)} → ${change.to.format(Dates.weekdayDayMonth)}"

/** [week]'s planned volume before and after the move, in [unit], distances in [units] (move SPEC AC 24). */
internal fun weekVolumeLine(
    week: MoveWeekVolume,
    unit: VolumeUnit,
    units: Units,
): String {
    val volume = { v: Double -> if (unit == VolumeUnit.DISTANCE_M) units.distanceWithUnit(v) else formatMinutes(v) }
    return "Week of ${week.monday.format(Dates.weekdayDayMonth)}: ${volume(week.before)} → ${volume(week.after)}"
}

/** The drawer's line for a deviation stored for its workout (move SPEC AC 114). */
internal fun deviationLine(deviation: AcceptedDeviation): String = "Deviation accepted: ${deviation.label} — ${deviation.reason}"

/** The day whose grid cell, by its bounds in [cells], holds [point]; null outside the grid (move SPEC AC 18, 20). */
internal fun dropTarget(
    cells: Map<LocalDate, Rect>,
    point: Offset,
): LocalDate? = cells.entries.firstOrNull { point in it.value }?.key

/**
 * The drawer's move of its workout (move SPEC AC 1–29, 65–74, 115–117), as [holder] keeps it in [move]: "Move to…",
 * enabled or with why not; its date picker; the preview; then what the last preview or save said.
 */
@Composable
internal fun MoveSection(
    move: MoveState,
    holder: CalendarHolder,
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
    holder: CalendarHolder,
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
    check.violations.forEach { violation ->
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Tag(violation.label, icon = AppIcons.Warning, iconTone = Tone.ATTENTION)
            Muted(violation.reason)
        }
    }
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
