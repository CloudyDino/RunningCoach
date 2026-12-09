package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.runningcoach.app.LoosePreview
import com.runningcoach.app.MoveEntryStatus
import com.runningcoach.domain.LooseEdits
import com.runningcoach.domain.MoveWeekVolume
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format

/** What deleting a calendar workout that is not part of a plan does. */
internal const val LOOSE_DELETE_EFFECT = "Deletes it from your calendar. Can't be undone."

/** Why a calendar workout's findings only warn: nothing stores a reason, and Suggestions raises them once saved. */
internal const val LOOSE_WARNINGS_NOTE = "These only warn; once saved, Suggestions lists what to change."

/**
 * The planned distance of each Monday–Sunday week [preview] touches, before and after, as the calendar's week column on
 * [weeks] reads it: the moved (or deleted) workout's chip distance leaves its week and, for a move, joins the one it moves
 * into. A week not on the grid is left out.
 */
internal fun looseWeekVolumes(
    weeks: List<CalendarWeek>,
    preview: LoosePreview,
): List<MoveWeekVolume> {
    val chipDistance = { id: Long, date: LocalDate ->
        weeks
            .asSequence()
            .flatMap { it.days }
            .filter { it.date == date }
            .flatMap { it.entries }
            .firstOrNull { it.event?.id == id }
            ?.plannedDistanceM ?: 0.0
    }
    val delta = mutableMapOf<LocalDate, Double>()
    if (preview.delete) {
        val week = mondayOnOrBefore(preview.date)
        delta[week] = (delta[week] ?: 0.0) - chipDistance(preview.eventId, preview.date)
    } else {
        preview.changes.forEach { change ->
            val distance = chipDistance(change.workoutId, change.from)
            val from = mondayOnOrBefore(change.from)
            val to = mondayOnOrBefore(change.to)
            delta[from] = (delta[from] ?: 0.0) - distance
            delta[to] = (delta[to] ?: 0.0) + distance
        }
    }
    return delta.keys.sorted().mapNotNull { monday ->
        weeks.firstOrNull { it.monday == monday }?.let { week ->
            val before = week.plannedDistanceM
            MoveWeekVolume(monday, before, (before + delta.getValue(monday)).coerceAtLeast(0.0))
        }
    }
}

/**
 * The drawer's move and deletion of a calendar workout that is not part of a plan (DOMAIN "Moving and deleting calendar
 * workouts"), as [holder] keeps it in [loose]: its label, "Move to…" and "Delete workout", enabled or with why not; the
 * date picker; the preview; then what the last preview or save said.
 */
@Composable
internal fun LooseWorkoutSection(
    loose: LooseState,
    weeks: List<CalendarWeek>,
    holder: LooseCalendarActions,
) {
    Hairline()
    Muted(LooseEdits.LABEL)
    val preview = loose.preview
    when {
        preview != null -> LoosePreviewView(loose, preview, looseWeekVolumes(weeks, preview), holder)
        loose.checking -> Muted("Checking…")
        // Deleted, the workout has nothing left to move or delete; the receipt says so.
        loose.deleted -> Unit
        loose.picking ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                DateField(
                    MOVE_DATE_LABEL,
                    null,
                    { holder.chooseLooseDate(it) },
                    loose::selectable,
                    // Its last day is a year on, so both carry the year.
                    help = "${loose.first.format(Dates.weekdayDayMonthYear)} to ${loose.last.format(Dates.weekdayDayMonthYear)}",
                    refusal = { loose.refusal(it, holder.state.value.today) },
                    // On a phone "Move to…" opens the date picker at once.
                    openPicker = windowClass.compact,
                )
                AppButton("Cancel", holder::cancelLoose, kind = ButtonKind.GHOST)
            }
        else -> {
            val enabled = loose.status == MoveEntryStatus.Enabled
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(MOVE_TO, holder::openLoosePicker, enabled = enabled, icon = AppIcons.Calendar)
                AppButton(DELETE_WORKOUT, { holder.openLooseDelete() }, kind = ButtonKind.DANGER, enabled = enabled)
            }
            when (val status = loose.status) {
                is MoveEntryStatus.Disabled -> Muted(status.reason)
                is MoveEntryStatus.Failure -> ErrorText(status.message)
                MoveEntryStatus.Enabled, null -> Unit
            }
        }
    }
    loose.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    loose.error?.let { Notice(it, tone = Tone.DANGER) }
    loose.outcome?.let { if (loose.verified) Receipt(it, null) else Notice(it, tone = Tone.ATTENTION) }
}

/**
 * A calendar workout's move, swap or deletion [preview]: each session with its dates (or the workout and what deleting
 * does), each week's planned distance before and after ([weekVolumes]), the hard blocks, then the findings it brings, which only warn;
 * Save (or Delete), enabled with no hard block, and Cancel.
 */
@Composable
private fun LoosePreviewView(
    loose: LooseState,
    preview: LoosePreview,
    weekVolumes: List<MoveWeekVolume>,
    holder: LooseCalendarActions,
) {
    val units = LocalUnits.current
    if (preview.delete) {
        Cap("Delete")
        Text("${preview.title}, ${preview.date.format(Dates.weekdayDayMonth)}", style = MaterialTheme.typography.bodyMedium)
        Muted(LOOSE_DELETE_EFFECT)
    } else {
        Cap(if (preview.changes.size > 1) "Swap" else "Move")
        preview.changes.forEach { Text(moveLine(it), style = MaterialTheme.typography.bodyMedium) }
    }
    weekVolumes.forEach { Muted(weekVolumeLine(it, VolumeUnit.DISTANCE_M, units)) }
    preview.check.hardBlocks.forEach { Notice(it, tone = Tone.DANGER, icon = AppIcons.Warning) }
    if (preview.check.hardBlocks.isEmpty()) {
        preview.warnings.forEach { ViolationRow(it) }
        when {
            preview.warnings.isNotEmpty() -> Muted(LOOSE_WARNINGS_NOTE)
            preview.delete -> Text(NO_RULE_PROBLEMS, style = MaterialTheme.typography.bodyMedium)
            else -> Text(NO_RULE_CONFLICTS, style = MaterialTheme.typography.bodyMedium)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        if (preview.delete) {
            AppButton("Delete", { holder.saveLoose() }, kind = ButtonKind.DANGER_FILLED, enabled = loose.canSave, busy = loose.saving)
        } else {
            AppButton("Save", { holder.saveLoose() }, kind = ButtonKind.PRIMARY, enabled = loose.canSave, busy = loose.saving)
        }
        AppButton("Cancel", holder::cancelLoose, kind = ButtonKind.GHOST, enabled = !loose.saving)
    }
}
