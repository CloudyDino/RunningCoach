package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.app.AvailabilityService
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing

/**
 * Settings → Time off and injuries (availability SPEC AC 59–75): where entries are added, why intervals.icu's could not
 * be read, one row per entry with Edit and Delete, then the open form or delete confirmation. It reads the list again
 * whenever it is shown.
 */
@Composable
fun TimeOffSection(holder: TimeOffHolder) {
    val state by holder.state.collectAsState()
    val awayState by holder.away.state.collectAsState()
    val editing by holder.spans.state.collectAsState()
    LaunchedEffect(holder) { holder.load() }
    Muted(TimeOffHolder.ADD_FROM_CALENDAR)
    state.eventsError?.let { Notice(it, tone = Tone.ATTENTION) }
    val rows = timeOffRows(state.events, awayState.rows, state.reports)
    if (rows.isEmpty()) {
        Muted("No time off or injuries.")
    } else {
        // Rows sit flush, divided by hairlines alone.
        Column {
            rows.forEach { row ->
                TimeOffRowView(row, holder)
                Hairline()
            }
        }
    }
    editing.editor?.let { SpanEditorSection(it, holder.spans) }
    editing.removal?.let { SpanRemovalSection(it, holder.spans) }
    AwayPeriodForm(holder.away)
    state.report?.let { InjuryReportForm(it, state.fieldErrors, holder) }
    state.removal?.let { row ->
        Text(removalQuestion(row.type, row.dates), style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton("Delete", { holder.confirmRemoval() }, kind = ButtonKind.DANGER_FILLED)
            AppButton("Cancel", holder::closeAll, kind = ButtonKind.GHOST)
        }
    }
    listOfNotNull(state.error, awayState.error).forEach { ErrorText(it) }
}

/**
 * One entry: its type and dates, its availability or report status and its source, its note, then Edit (not for an
 * event with sport limits, which says why; SPEC-3) and Delete (AC 61–64).
 */
@Composable
private fun TimeOffRowView(
    row: TimeOffRow,
    holder: TimeOffHolder,
) {
    val sportLimits = (row.entry as? TimeOffEntry.Event)?.span?.canTrainSports?.isNotEmpty() == true
    Row(
        Modifier.fillMaxWidth().padding(vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text("${row.type} · ${row.dates}", style = MaterialTheme.typography.bodyMedium)
            Muted("${row.status} · ${row.source}")
            row.note?.let { Muted(it) }
            if (sportLimits) Muted(AvailabilityService.SPORT_LIMITS)
        }
        AppButton("Edit", { holder.edit(row) }, kind = ButtonKind.GHOST, enabled = !sportLimits)
        AppButton("Delete", { holder.delete(row) }, kind = ButtonKind.DANGER)
    }
}

/** An injury report's form (AC 70, 71): its start, note and resolved-on date, blank while it is open, then Save and Cancel. */
@Composable
private fun InjuryReportForm(
    draft: InjuryReportDraft,
    fieldErrors: Map<String, String>,
    holder: TimeOffHolder,
) {
    Panel {
        DateField("Started", draft.start, holder::setReportStart, { true }, error = fieldErrors[TimeOffHolder.FIELD_START])
        Field("Note", draft.note, holder::setReportNote, placeholder = "Optional")
        DateField(
            "Resolved on",
            draft.resolvedOn,
            holder::setReportResolved,
            { true },
            error = fieldErrors[TimeOffHolder.FIELD_RESOLVED],
            help = "Blank while it's still open.",
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton("Save", { holder.saveReport() }, kind = ButtonKind.PRIMARY)
            if (draft.resolvedOn != null) AppButton("Still open", { holder.setReportResolved(null) }, kind = ButtonKind.GHOST)
            AppButton("Cancel", holder::closeAll, kind = ButtonKind.GHOST)
        }
    }
}
