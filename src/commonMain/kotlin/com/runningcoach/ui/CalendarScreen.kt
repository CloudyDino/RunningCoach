package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.Disclosure
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.format

/**
 * The month grid (Monday first) with week totals, plan folder choice and a workout detail panel, under [athleteName];
 * docked, the panel shows today's or the next workout until one is chosen (CA-12), and overlaid over a scrim, Esc or a
 * click on the scrim closes it (SPEC AC 112). A click or drag on empty day space opens the span editor in the panel, and
 * an away period's detail offers [onManageAway], which opens Settings (availability SPEC AC 1–9, 32).
 */
@Composable
internal fun CalendarScreen(
    holder: CalendarHolder,
    athleteName: String? = null,
    lock: LockState? = null,
    pendingPanel: @Composable () -> Unit = {},
    onManageAway: () -> Unit = {},
) {
    val state by holder.state.collectAsState()
    val editing by holder.spans.state.collectAsState()
    val editor = editing.editor
    // The edit gate's answer and the pending-write panels: both stay empty and quiet on a device that keeps no
    // history and loses no write, so nothing web-only renders there (§3.5, §3.6).
    val gateStatus by holder.gate.status.collectAsState()
    val recoveryState by holder.recovery.state.collectAsState()
    val locked = lock?.locked() ?: false
    LaunchedEffect(holder) { holder.refreshRecovery() }
    val width = LocalWindowWidth.current
    // In a phone frame the month is the shared agenda, day by day, and the detail a bottom sheet (PLAN phase 4).
    val phone = windowClass.compact
    // From the Wide width the detail docks beside the grid; below it, it overlays the grid, whose weeks become strips so
    // the drawer leaves each week's summary in view.
    val docked = !phone && width >= Breakpoints.Wide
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
                        if (gateStatus.loading) Muted("Checking this workout…")
                        gateStatus.notice?.let { Muted(it) }
                        gateStatus.error?.let { ErrorText(it) }
                        if (gateStatus.external) {
                            Muted(
                                "This plan's details aren't in intervals.icu yet, so it's checked as an outside plan. A new plan, revision or realign in the desktop app can enable full checks.",
                            )
                            if (state.move?.preview == null && state.delete?.preview == null) Muted(DESKTOP_SETTINGS_UNKNOWN)
                        }
                        if (gateStatus.needsMethod) {
                            Muted(methodQuestion(null))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                                MethodId.entries.forEach { method ->
                                    AppButton(method.displayName, { holder.gate.chooseMethod(method) }, enabled = !locked)
                                }
                            }
                        }
                        if (gateStatus.needsHistory) {
                            Muted(
                                "RunningCoach on the web keeps its own record of your changes in this browser. Changes made in the desktop app, or before this browser's data was cleared, aren't known here.",
                            )
                            Muted(
                                "Edit this plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.",
                            )
                            AppButton("Continue", { holder.startGateHistory() }, enabled = !locked)
                        }
                        if ((state.move?.preview != null || state.delete?.preview != null) && holder.gate.partialHistory) {
                            val notes =
                                listOfNotNull(
                                    "Away periods set only in the desktop app aren't known here. Add them in intervals.icu.",
                                    DESKTOP_SETTINGS_UNKNOWN.takeIf { gateStatus.external },
                                    "Edit this plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.",
                                )
                            // On a phone they fold into one line over the check (G9).
                            if (windowClass.compact) {
                                Disclosure(ABOUT_WEB_CHANGES, notes.joinToString(" "))
                            } else {
                                notes.forEach { Muted(it) }
                            }
                        }
                        val move = state.move?.takeIf { it.workoutId == workoutId }
                        val delete = state.delete?.takeIf { it.workoutId == workoutId }
                        // An open move hides the deletion (availability SPEC AC 86), and an open delete check the move.
                        if (delete?.open != true) move?.let { MoveSection(it, holder) }
                        if (move?.open != true) delete?.let { DeleteSection(it, holder) }
                        state.loose?.takeIf { it.eventId == selection.entry.event?.id }?.let {
                            LooseWorkoutSection(
                                it,
                                state.weeks,
                                holder,
                            )
                        }
                    }
                }
            }
            selection is CalendarSelection.Span -> {
                {
                    val removal = editing.removal?.takeIf { it.span.eventId == selection.entry.span.eventId }
                    SpanDetail(
                        selection.entry,
                        holder.spans,
                        removal,
                        state.spanReceipt,
                        holder::clearSelection,
                        holder::editSpan,
                        holder::deleteSpan,
                        onManageAway,
                    )
                }
            }
            else -> null
        }
    val month = state.month
    val athlete by holder.athlete.collectAsState()
    val agenda = rememberPhoneCalendar(month, state.loading, active = phone, athlete)
    // As on the grid, empty days and chips take no gesture while a move or delete check is open (AC 9).
    val gesturesOpen = state.move?.open != true && state.delete?.open != true && state.loose?.open != true
    val moved =
        shownMove(state.move, state.weeks, holder::draggable) +
            shownLooseMove(state.loose, state.weeks) { holder.draggable(it) && holder.looseWorkout(it) }
    Box(Modifier.fillMaxHeight()) {
        Page(
            month?.format(Dates.monthYear) ?: "Calendar",
            context = athleteName,
            loading = state.loading,
            // Month navigation sits by the title it changes, the plan picker at the far right (SPEC AC 111).
            titleActions = {
                IconAction(AppIcons.ChevronLeft, "Previous month", { holder.stepMonth(-1) }, enabled = !locked)
                IconAction(AppIcons.ChevronRight, "Next month", { holder.stepMonth(1) }, enabled = !locked)
                AppButton("Today", {
                    holder.showToday()
                    if (phone) agenda.showToday()
                }, enabled = !locked)
            },
            actions = {
                IconAction(AppIcons.Refresh, "Refresh", { holder.refresh() }, enabled = !state.loading && !locked)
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
                        enabled = state.lockHint == null && !locked,
                        subtitleOf = { f -> "Applied".takeIf { f != null && f.id == state.appliedPlanId } },
                    )
                }
            },
            footer =
                agenda.rangeBar(phone && gesturesOpen && !locked && editor == null) { days, kind ->
                    holder.startRange(days.start)
                    holder.rangeTo(days.endInclusive)
                    holder.endRange()
                    holder.spans.setKind(kind)
                },
            // The month, its arrows and Today stay in view over the agenda.
            pinnedHeader = phone,
            scrollKey = month,
        ) {
            // From the Medium width the legend also explains the chip states; the agenda's cards name their zones.
            val strides = state.weeks.any { w -> w.days.any { d -> d.entries.any { it.zone == Zone.STRIDE } } }
            if (!phone) Legend(width >= Breakpoints.Medium, strides)
            if (selection !is CalendarSelection.Entry) gateStatus.error?.let { ErrorText(it) }
            state.error?.let { ErrorText(it) }
            recoveryState.message?.let { Muted(it) }
            pendingPanel()
            if (recoveryState.pending.isNotEmpty()) {
                Muted(PENDING_CALENDAR_EDIT)
                recoveryState.pending.groupBy { it.athleteId }.forEach { (pendingAthleteId, pending) ->
                    Text(holder.athleteNames(pendingAthleteId), style = MaterialTheme.typography.titleSmall)
                    pending.forEach { edit ->
                        Panel(Modifier.fillMaxWidth()) {
                            Text(edit.label, style = MaterialTheme.typography.bodyMedium)
                            Muted("Check this athlete's calendar. The earlier request could still arrive after release.")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                                AppButton(
                                    "Check again",
                                    { holder.refreshRecovery() },
                                    enabled = !recoveryState.busy && !locked,
                                )
                                AppButton(
                                    "I've checked intervals.icu — release",
                                    { holder.confirmPendingEdit(edit) },
                                    enabled = !recoveryState.busy && !locked,
                                )
                            }
                        }
                    }
                }
            }
            state.unfinishedDeletes.forEach { UnfinishedDeleteNotice(it, state.retrying, holder) }
            state.retryError?.let { Notice(it, tone = Tone.DANGER) }
            state.spanNotice?.let { Notice(it, tone = Tone.ATTENTION) }
            if (state.planSettingsUnknown && holder.gate.partialHistory) Muted(PLAN_SETTINGS_UNKNOWN)
            if (state.awayUnreadable) Notice(AWAY_UNREADABLE_NOTE, tone = Tone.ATTENTION)
            (state.calendar as? FolderCalendar.Misaligned)?.let { Notice(it.error, tone = Tone.ATTENTION) }
            if (phone) {
                PhoneCalendarAgenda(
                    agenda,
                    previewWeeks(state.weeks, moved),
                    selection,
                    gesturesOpen && !locked,
                    holder::draggable,
                    { if (!locked) holder.select(it) },
                    holder::clickDay,
                    { entry, day -> holder.drop(entry, day) },
                    Modifier.fillMaxWidth(),
                    selectionEnabled = !locked,
                )
                if (state.weeks.isEmpty() && !state.loading) Muted("Nothing on the calendar for this month.")
                return@Page
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
                MonthGridView(
                    // The week column follows the sessions shown on their new dates (QA-20).
                    previewWeeks(state.weeks, moved),
                    selection,
                    strips = !docked,
                    Modifier.weight(1f),
                    { if (!locked) holder.select(it) },
                    { !locked && holder.draggable(it) },
                    moved,
                    state.range?.days,
                    DayGestures(holder::clickDay, holder::startRange, holder::rangeTo, holder::endRange),
                    selectionEnabled = !locked,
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
        if (phone && detail != null) {
            CalendarDetailSheet(detail, holder::escape)
        } else if (!docked && detail != null) {
            Scrim(holder::clearSelection)
            val pad = pagePadding()
            OverlayDrawer(
                // The editor takes the focus as it opens, not as its fields change.
                if (editor != null) SpanEditor::class else selection,
                // A control that had the focus goes as the picker, the preview, the delete check or a span's delete
                // confirmation opens or closes, so the drawer takes it back.
                listOf(
                    state.move?.let { it.picking to (it.preview != null) },
                    state.delete?.preview != null,
                    editing.removal != null,
                    state.loose?.let { it.picking to (it.preview != null) },
                ),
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
