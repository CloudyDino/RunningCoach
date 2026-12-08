package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.app.AvailabilityService
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PointerKind
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing

/**
 * How the Calendar adds time off, on every platform: by tap or a long press and drag in a phone frame or once a touch was
 * seen ([PointerKind]), else by click or drag (T2).
 */
@Composable
internal fun addFromCalendarHint(): String =
    if (windowClass.compact || PointerKind.touch.value) TimeOffHolder.ADD_FROM_CALENDAR_ANY_POINTER else TimeOffHolder.ADD_FROM_CALENDAR

/**
 * Settings → Time off and injuries (availability SPEC AC 59–75): where entries are added, why intervals.icu's or the
 * app's could not be read, each on its own (COR-6), the line once an entry changed was gone, one row per entry with Edit
 * and Delete, and the open form or delete confirmation right under its row (COR-7). Rows come current and upcoming
 * first, then those that ended in the last [TimeOffHolder.RECENT_DAYS] days, each under a small heading; older ones sit
 * behind "Show older (N)". It reads the list again whenever it is shown. [addHint] says how entries are added.
 */
@Composable
fun TimeOffSection(
    holder: TimeOffHolder,
    addHint: String = addFromCalendarHint(),
) {
    val state by holder.state.collectAsState()
    val awayState by holder.away.state.collectAsState()
    val editing by holder.spans.state.collectAsState()
    LaunchedEffect(holder) { holder.load() }
    Muted(addHint)
    listOfNotNull(state.eventsError, state.reportsError).forEach { Notice(it, tone = Tone.ATTENTION) }
    state.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    val rows = timeOffRows(state.events, awayState.rows, state.reports)
    val groups = timeOffGroups(rows, holder.today(), TimeOffHolder.RECENT_DAYS)
    val shown = groups.current + groups.recent + if (state.showOlder) groups.older else emptyList()
    val opened = shown.filter { opensAt(it, state, awayState, editing) }
    if (rows.isEmpty()) {
        Muted("No time off or injuries.")
    } else {
        // Rows sit flush, divided by hairlines alone.
        Column {
            val list: @Composable (List<TimeOffRow>) -> Unit = { group ->
                group.forEach { row ->
                    TimeOffRowView(row, holder)
                    if (row in opened) OpenAtRow(row, holder, state, awayState, editing)
                    Hairline()
                }
            }
            if (groups.current.isNotEmpty()) GroupHeading(TimeOffHolder.CURRENT_HEADING)
            list(groups.current)
            if (groups.recent.isNotEmpty()) GroupHeading(TimeOffHolder.RECENT_HEADING)
            list(groups.recent)
            if (groups.older.isNotEmpty()) {
                AppButton(
                    TimeOffHolder.olderToggle(groups.older.size, state.showOlder),
                    holder::toggleOlder,
                    Modifier.padding(vertical = Spacing.s),
                    kind = ButtonKind.GHOST,
                )
                if (state.showOlder) {
                    Hairline()
                    list(groups.older)
                }
            }
        }
    }
    // A form whose entry is no longer listed, and a failure with none open, show below the list.
    if (opened.isEmpty()) {
        editing.editor?.let { SpanEditorSection(it, holder.spans) }
        editing.removal?.let { SpanRemovalSection(it, holder.spans) }
        AwayPeriodForm(holder.away)
        state.report?.let { InjuryReportForm(it, state.fieldErrors, holder) }
        listOfNotNull(state.error, awayState.error).forEach { ErrorText(it) }
    }
}

/** A group's small heading above its first row. */
@Composable
private fun GroupHeading(text: String) = Cap(text, Modifier.padding(top = Spacing.l, bottom = Spacing.xs))

/** What is open for [row]'s entry, under it: its form or delete confirmation, then why the last change failed (COR-7). */
@Composable
private fun OpenAtRow(
    row: TimeOffRow,
    holder: TimeOffHolder,
    state: TimeOffState,
    awayState: AwayPeriodsState,
    editing: SpanEditing,
) {
    Column(Modifier.padding(bottom = Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        when (row.entry) {
            is TimeOffEntry.Event -> {
                editing.editor?.let { SpanEditorSection(it, holder.spans) }
                editing.removal?.let { SpanRemovalSection(it, holder.spans) }
            }
            is TimeOffEntry.Away -> if (state.removal != row) AwayPeriodForm(holder.away)
            is TimeOffEntry.Report -> if (state.removal != row) state.report?.let { InjuryReportForm(it, state.fieldErrors, holder) }
        }
        if (state.removal == row) {
            Text(removalQuestion(row.type, row.dates), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton("Delete", { holder.confirmRemoval() }, kind = ButtonKind.DANGER_FILLED)
                AppButton("Cancel", holder::closeAll, kind = ButtonKind.GHOST)
            }
        }
        when (row.entry) {
            is TimeOffEntry.Event -> Unit
            is TimeOffEntry.Away -> awayState.error?.let { ErrorText(it) }
            is TimeOffEntry.Report -> state.error?.let { ErrorText(it) }
        }
    }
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
        if (windowClass.compact) {
            // On a phone the row keeps its width for its two lines; Edit and Delete are in its overflow menu (T1).
            var menu by remember { mutableStateOf(false) }
            Box {
                IconAction(AppIcons.More, "Actions for ${row.type} · ${row.dates}", { menu = true }, bordered = false)
                AppMenu(menu, { menu = false }, header = "${row.type} · ${row.dates}") {
                    if (!sportLimits) {
                        MenuRow("Edit", {
                            menu = false
                            holder.edit(row)
                        })
                    }
                    MenuAction("Delete") {
                        menu = false
                        holder.delete(row)
                    }
                }
            }
        } else {
            AppButton("Edit", { holder.edit(row) }, kind = ButtonKind.GHOST, enabled = !sportLimits)
            AppButton("Delete", { holder.delete(row) }, kind = ButtonKind.DANGER)
        }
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
