package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AvailabilityService
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Inset
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WorkoutProfile
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.detailTitle
import com.runningcoach.ui.theme.ext
import kotlinx.datetime.format

/**
 * The month grid (Monday first) with week totals, plan folder choice and a workout detail panel, under [athleteName];
 * docked, the panel shows today's or the next workout until one is chosen (CA-12), and overlaid over a scrim, Esc or a
 * click on the scrim closes it (SPEC AC 112). A click or drag on empty day space opens the span editor in the panel, and
 * an away period's detail offers [onManageAway], which opens Settings (availability SPEC AC 1–9, 32).
 */
@Composable
fun CalendarScreen(
    holder: CalendarHolder,
    athleteName: String? = null,
    onManageAway: () -> Unit = {},
) {
    val state by holder.state.collectAsState()
    val editing by holder.spans.state.collectAsState()
    val editor = editing.editor
    val width = LocalWindowWidth.current
    // From the Wide width the detail docks beside the grid; below it, it overlays the grid, whose weeks become strips so
    // the drawer leaves each week's summary in view.
    val docked = width >= Breakpoints.Wide
    val selection = state.shownSelection(docked)
    // The docked default entry offers its move as a chosen chip does.
    LaunchedEffect(selection, state.selection == null) { holder.showDefault(selection) }
    val detail: (@Composable () -> Unit)? =
        when {
            editor != null -> {
                { SpanEditorSection(editor, holder.spans) }
            }
            selection is CalendarSelection.Entry -> {
                {
                    val workoutId = selection.entry.workout?.id
                    WorkoutDetail(selection.entry, holder::clearSelection, state.deviations[workoutId].orEmpty()) {
                        val move = state.move?.takeIf { it.workoutId == workoutId }
                        val delete = state.delete?.takeIf { it.workoutId == workoutId }
                        // An open move hides the deletion (availability SPEC AC 86), and an open delete check the move.
                        if (delete?.open != true) move?.let { MoveSection(it, holder) }
                        if (move?.open != true) delete?.let { DeleteSection(it, holder) }
                    }
                }
            }
            selection is CalendarSelection.Span -> {
                {
                    val removal = editing.removal?.takeIf { it.span.eventId == selection.entry.span.eventId }
                    SpanDetail(selection.entry, holder, removal, state.spanReceipt, onManageAway)
                }
            }
            else -> null
        }
    val month = state.month
    Box(Modifier.fillMaxHeight()) {
        Page(
            month?.format(Dates.monthYear) ?: "Calendar",
            context = athleteName,
            loading = state.loading,
            // Month navigation sits by the title it changes, the plan picker at the far right (SPEC AC 111).
            titleActions = {
                IconAction(AppIcons.ChevronLeft, "Previous month", { holder.stepMonth(-1) })
                IconAction(AppIcons.ChevronRight, "Next month", { holder.stepMonth(1) })
                AppButton("Today", { holder.showToday() })
            },
            actions = {
                IconAction(AppIcons.Refresh, "Refresh", { holder.refresh() }, enabled = !state.loading)
                if (state.folders.isNotEmpty()) {
                    val folder = state.folders.firstOrNull { it.id == state.selectedFolderId }
                    // No other plan while a move saves or a deletion is sent, so its outcome stays in view (move-B RR-2, COR-4).
                    state.lockHint?.let { Muted(it, Modifier.align(Alignment.CenterVertically)) }
                    Dropdown<FolderSnapshot?>(
                        state.folders,
                        folder,
                        { f -> f?.let { pickerLabel(it, state.methods[it.id]) } ?: "No plan" },
                        { f -> f?.let { holder.selectFolder(it.id) } },
                        Modifier.widthIn(max = 340.dp),
                        prefix = "Plan",
                        enabled = state.lockHint == null,
                        subtitleOf = { f -> "Applied".takeIf { f != null && f.id == state.appliedPlanId } },
                    )
                }
            },
        ) {
            // From the Medium width the legend also explains the chip states.
            val strides = state.weeks.any { w -> w.days.any { d -> d.entries.any { it.zone == Zone.STRIDE } } }
            Legend(width >= Breakpoints.Medium, strides)
            state.error?.let { ErrorText(it) }
            state.unfinishedDeletes.forEach { UnfinishedDeleteNotice(it, state.retrying, holder) }
            state.retryError?.let { Notice(it, tone = Tone.DANGER) }
            state.spanNotice?.let { Notice(it, tone = Tone.ATTENTION) }
            if (state.awayUnreadable) Notice(AWAY_UNREADABLE_NOTE, tone = Tone.ATTENTION)
            (state.calendar as? FolderCalendar.Misaligned)?.let { Notice(it.error, tone = Tone.ATTENTION) }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
                val moved = shownMove(state.move, state.weeks, holder::draggable)
                MonthGridView(
                    // The week column follows the sessions shown on their new dates (QA-20).
                    previewWeeks(state.weeks, moved),
                    selection,
                    strips = !docked,
                    Modifier.weight(1f),
                    holder::select,
                    holder::draggable,
                    moved,
                    state.range?.days,
                    DayGestures(holder::clickDay, holder::startRange, holder::rangeTo, holder::endRange),
                ) { entry, day ->
                    holder.drop(entry, day)
                }
                if (docked) {
                    Box(Modifier.width(DrawerWidth)) {
                        if (detail == null) {
                            Panel(Modifier.fillMaxWidth()) {
                                Cap("Workout")
                                Muted("Select a workout to see its steps and how it went.", small = false)
                            }
                        } else {
                            detail()
                        }
                    }
                }
            }
            if (state.weeks.isEmpty() && !state.loading) Muted("Nothing on the calendar for this month.")
        }
        if (!docked && detail != null) {
            Scrim(holder::clearSelection)
            val pad = pagePadding()
            OverlayDrawer(
                // The editor takes the focus as it opens, not as its fields change.
                if (editor != null) SpanEditor::class else selection,
                // A control that had the focus goes as the picker, the preview, the delete check or a span's delete
                // confirmation opens or closes, so the drawer takes it back.
                listOf(state.move?.let { it.picking to (it.preview != null) }, state.delete?.preview != null, editing.removal != null),
                holder::escape,
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(start = pad, top = DrawerTop, end = pad, bottom = pad)
                    .widthIn(max = DrawerWidth),
                detail,
            )
        }
    }
}

/**
 * A workout's date, zone and state, its profile and steps, its text behind a toggle (shown from the start when it has
 * no structured doc), planned against done, for a run its intervals.icu page (SPEC AC 109, 110), each of its accepted
 * [deviations] (move SPEC AC 114), then its [move].
 */
@Composable
private fun WorkoutDetail(
    entry: DayEntry,
    onClose: () -> Unit,
    deviations: List<AcceptedDeviation>,
    move: @Composable () -> Unit,
) {
    val units = LocalUnits.current
    val uriHandler = LocalUriHandler.current
    val doc = entry.workout?.doc
    var showText by remember(entry) { mutableStateOf(showsTextAtFirst(doc)) }
    Panel(Modifier.fillMaxWidth()) {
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
        entry.workout?.description?.takeIf { it.isNotBlank() }?.let { text ->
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
                columnGap = 0.dp,
                headerGap = Spacing.s,
            )
        }
        if (entry.state == EntryState.MISSED) Muted("Not completed by the end of its day.")
        if (entry.state == EntryState.UNSHARED) Muted(UNSHARED_DETAIL)
        if (entry.state == EntryState.EXCUSED) Muted(EXCUSED_DETAIL)
        CalendarHolder.activityUrl(entry)?.let { url ->
            AppButton("Open in intervals.icu", { uriHandler.openUri(url) }, kind = ButtonKind.GHOST)
        }
        deviations.forEach { Muted(deviationLine(it)) }
        move()
    }
}

/**
 * A span's category, name, covered days, training availability with a Limited span's cap, and note (AC 22, 30), with
 * the [receipt] of its save; then, for a span event, Edit (not for one with sport limits, SPEC-3) and Delete, or its
 * delete confirmation, [removal], and for an away period "Manage in Settings", [onManageAway] (availability SPEC AC
 * 27, 31, 32, 44).
 */
@Composable
private fun SpanDetail(
    entry: SpanEntry,
    holder: CalendarHolder,
    removal: SpanRemoval?,
    receipt: String?,
    onManageAway: () -> Unit,
) {
    val span = entry.span
    val kind = span.kind
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Cap(kind.displayName, color = ext.span(kind))
                Text(entry.title, style = MaterialTheme.typography.detailTitle)
            }
            IconAction(AppIcons.Close, "Close", holder::clearSelection, bordered = false)
        }
        Text(entry.dates, style = DataStyles.table)
        Text(entry.availability, style = DataStyles.table)
        entry.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        receipt?.let { Receipt(it, null) }
        Hairline()
        val sportLimits = !span.canTrainSports.isNullOrEmpty()
        when {
            kind == SpanKind.AWAY -> AppButton(MANAGE_IN_SETTINGS, onManageAway, kind = ButtonKind.GHOST)
            removal != null -> SpanRemovalSection(removal, holder.spans)
            else -> {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    AppButton("Edit", { holder.editSpan(span) }, enabled = !sportLimits)
                    AppButton("Delete", { holder.deleteSpan(span) }, kind = ButtonKind.DANGER)
                }
                if (sportLimits) Muted(AvailabilityService.SPORT_LIMITS)
            }
        }
    }
}
