package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutProfile
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.detailTitle
import kotlinx.datetime.format

/** The intervals.icu page of activity [id]. */
fun intervalsActivityUrl(id: String): String = "https://intervals.icu/activities/$id"

/** The intervals.icu page of [entry]'s run, by the activity's id, null for an entry with no run (SPEC AC 110). */
fun intervalsActivityUrl(entry: DayEntry): String? = entry.activity?.let { intervalsActivityUrl(it.id) }

/**
 * The structured steps the drawer shows for [entry]: its plan workout's, else, for an event no plan workout is known
 * for (a loose workout, or one whose plan link only another device's history records), the event's own `workout_doc`.
 */
internal fun detailDoc(entry: DayEntry): WorkoutDoc? = entry.workout?.doc ?: entry.event?.doc

/**
 * A workout's date, zone and state, its profile and steps, its text behind a toggle (shown from the start when it has
 * no structured doc), planned against done, for a run its intervals.icu page (SPEC AC 109, 110), each of its accepted
 * [deviations] (move SPEC AC 114), then [actions]: the desktop app's move and delete, or the web app's checks and edits.
 */
@Composable
internal fun WorkoutDetail(
    entry: DayEntry,
    onClose: () -> Unit,
    deviations: List<AcceptedDeviation>,
    actions: @Composable () -> Unit,
) {
    val units = LocalUnits.current
    val uriHandler = LocalUriHandler.current
    val doc = detailDoc(entry)
    var showText by remember(entry) { mutableStateOf(showsTextAtFirst(doc)) }
    Panel(Modifier.fillMaxWidth().takesFocusFromKeyboardChoice(entry)) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap("${entry.date.format(Dates.weekdayDayMonth)} · ${entry.kindLabel}")
                Text(entry.title, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", onClose, bordered = false)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            when (entry.state) {
                EntryState.COMPLETED -> Tag("Done", Tone.SUCCESS)
                EntryState.MISSED -> Tag("Missed", Tone.DANGER)
                EntryState.EXCUSED -> Tag("Excused")
                EntryState.PLANNED -> Tag(if (entry.notApplied) NOT_APPLIED else "Planned")
                EntryState.UNPLANNED -> Tag("Not in the plan")
                EntryState.NOTE -> Tag("Calendar note")
                EntryState.UNSHARED -> Tag("Not a run")
            }
            if (entry.fromAppliedPlan) Tag(FROM_APPLIED_PLAN)
            // Off target is a neutral tag led by a warning triangle, never a colour alone.
            entry.offTargetLabel(units)?.let { Tag(it, icon = AppIcons.Warning, iconTone = Tone.ATTENTION) }
        }
        val bars = profileBars(doc)
        if (bars.isNotEmpty()) WorkoutProfile(bars)
        val steps = stepRows(doc, units)
        if (steps.isNotEmpty()) Inset { steps.forEach { StepLine(it) } }
        (entry.workout?.description ?: entry.event?.description)?.takeIf { it.isNotBlank() }?.let { text ->
            AppButton(if (showText) "Hide workout text" else "Show workout text", { showText = !showText }, kind = ButtonKind.GHOST)
            if (showText) Text(text.trim(), style = DataStyles.text)
        }
        val rows = plannedAgainstDone(entry, units)
        if (rows.isNotEmpty()) {
            DataTable(
                listOf(
                    TableColumn("", weight = 1f),
                    TableColumn("Planned", CellKind.NUMERIC, 1f),
                    TableColumn("Done", CellKind.NUMERIC, 1f),
                ),
                rows,
                columnGap = FlushColumns,
                headerGap = Spacing.s,
            )
        }
        if (entry.state == EntryState.MISSED) Muted("Not completed by the end of its day.")
        if (entry.state == EntryState.UNSHARED) Muted(UNSHARED_DETAIL)
        if (entry.state == EntryState.EXCUSED) Muted(EXCUSED_DETAIL)
        intervalsActivityUrl(entry)?.let { url ->
            AppButton("Open in intervals.icu", { uriHandler.openUri(url) }, kind = ButtonKind.GHOST)
        }
        deviations.forEach { Muted(deviationLine(it)) }
        actions()
    }
}

/** The planned-against-done table's columns sit flush; its numbers align by their own padding. */
private val FlushColumns = 0.dp
