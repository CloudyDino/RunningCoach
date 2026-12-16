package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.domain.Availability
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.Disclosure
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.Spacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/** Said in place of Accept on a card the web doesn't write. */
internal const val ACCEPT_ON_DESKTOP = "Accept this suggestion in the desktop app."

/** Said in place of Accept on a card of a plan picked that isn't applied to the athlete's calendar. */
internal const val APPLIED_PLAN_REQUIRED = "Away revisions require the plan applied to the athlete's calendar."

/** Said once on the web's Suggestions page, as a write elsewhere between its check and its save may be overwritten. */
internal const val ONE_PLACE_AT_A_TIME =
    "Edit a plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten."

/** On a phone, the one line that opens what the web can't know about changes made elsewhere. */
internal const val ABOUT_WEB_CHANGES = "About changes made here"

/** Said until the browser keeps its own record of the applied plan's changes. */
internal const val WEB_RECORD_NOTE =
    "RunningCoach on the web keeps its own record in this browser; changes made elsewhere aren't known here."

/**
 * The Suggestions page on every platform, laid out as the desktop's was: the header with when the analysis finished,
 * the plan picker and Analyse again; the write rule; the method question; the race goal; and the triage list, each row
 * opening to its card. The device's unfinished writes ([recoveryPanels], [recovery]) show above them and are read
 * again when the page opens; where [gate] checks this device's plan history, the page asks to start keeping it first
 * and says what this device can't know, and the method question starts the browser's record with it. Nothing changes
 * while [lock] holds (Q1); each receipt offers [onViewCalendar].
 */
@Composable
internal fun SuggestionsScreen(
    holder: SuggestionsHolder,
    realign: RealignHolder,
    gate: PlanHistoryGate,
    recovery: SuggestionsRecovery,
    lock: LockState,
    athleteName: String? = null,
    timeOff: TimeOffHolder? = null,
    onViewCalendar: (() -> Unit)? = null,
    scope: CoroutineScope,
    recoveryPanels: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val state by holder.state.collectAsState()
    val realigning by realign.state.collectAsState()
    val gateState by gate.state.collectAsState()
    val recoveryBusy by recovery.busy.collectAsState()
    val locked = lock.locked()
    val policy = holder.policy
    var setupFor by remember(holder) { mutableStateOf<Pair<String, Long>?>(null) }
    var setupError by remember(holder) { mutableStateOf<String?>(null) }
    var requestedFor by remember(holder) { mutableStateOf<Pair<String, Long>?>(null) }
    LaunchedEffect(gate, recovery, holder.selectedAthleteId, state.selectionEpoch) {
        val selected = holder.selectedAthleteId
        val epoch = holder.selectionEpoch
        setupFor = null
        setupError = null
        try {
            refreshSuggestionsSetup(
                gate,
                recovery,
                selected,
                selectionIsCurrent = { holder.selectedAthleteId == selected && holder.selectionEpoch == epoch },
                onReady = { setupFor = selected to epoch },
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            if (holder.selectedAthleteId == selected && holder.selectionEpoch == epoch) {
                setupError = SuggestionsHolder.CHECK_UNFINISHED_WRITES
            }
        }
    }
    val availability =
        suggestionsAvailability(
            gateReady = gateState.readyFor(holder.selectedAthleteId),
            setupIsCurrent = setupFor == (holder.selectedAthleteId to holder.selectionEpoch),
            holderLoading = state.loading,
            gateBusy = gateState.busy,
            recoveryBusy = recoveryBusy,
        )
    val ready = availability.contentReady
    LaunchedEffect(holder, ready, state.stale, state.context, state.loading, holder.selectedAthleteId, holder.selectionEpoch) {
        val selected = holder.selectedAthleteId to holder.selectionEpoch
        if (ready && !state.loading) {
            when {
                state.stale -> holder.analyseIfStale()
                state.context == null && requestedFor != selected -> {
                    requestedFor = selected
                    holder.analyse()
                }
            }
        }
    }
    DisposableEffect(holder) { onDispose { holder.cancelThreshold() } }
    val context = state.context.takeIf { ready && state.athleteId == holder.selectedAthleteId }
    val planName = analysedPlanName(context, state.selectedFolderId)
    // Whether the page shows what this device can't know, from its own capability, never from the platform.
    val unknown = gate.partialHistory
    // Whether the report form is open; a new analysis that shows an injury closes it (B-39).
    var reporting by remember(holder.selectedAthleteId, state.selectionEpoch) { mutableStateOf(false) }
    var previousActiveInjury by remember { mutableStateOf(context?.activeInjury) }
    LaunchedEffect(context?.activeInjury) {
        if (previousActiveInjury != context?.activeInjury && context?.activeInjury != null && reporting) reporting = false
        previousActiveInjury = context?.activeInjury
    }
    val isReportCurrent = {
        reporting && state.athleteId == holder.selectedAthleteId && state.selectionEpoch == holder.selectionEpoch
    }
    val onOpenReport: () -> Unit = { if (!lock.isLocked()) reporting = true }
    val onCloseReport: () -> Unit = { reporting = false }
    Page(
        AppTab.SUGGESTIONS.title,
        context = athleteName,
        contextDetail = planName.takeUnless { planPickerShown(context) },
        loading = availability.loading || state.writing,
        actions = {
            SuggestionsHeaderActions(
                state.analysedAt,
                context,
                state.selectedFolderId,
                { if (!lock.isLocked()) holder.selectFolder(it) },
                // As the page's reload did, the analysis runs after the history check.
                {
                    if (!lock.isLocked()) {
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            val athlete = holder.selectedAthleteId
                            val epoch = holder.selectionEpoch
                            refreshSuggestionsSetup(
                                gate,
                                recovery,
                                athlete,
                                selectionIsCurrent = { holder.selectedAthleteId == athlete && holder.selectionEpoch == epoch },
                                onReady = {
                                    setupFor = athlete to epoch
                                    setupError = null
                                    if (gate.state.value.readyFor(athlete)) {
                                        requestedFor = athlete to epoch
                                        holder.analyse()
                                    }
                                },
                            )
                        }
                    }
                },
                !lock.isLocked() && !state.loading && !state.writing && !gateState.busy,
                pickerEnabled = !lock.isLocked() && !state.loading && !state.writing,
            ) {
                // As before, Report sits in the header once the selected athlete's analysis is shown.
                if (context != null && timeOff != null) {
                    SuggestionsReportAction(context.activeInjury != null, reporting, enabled = !lock.isLocked()) { onOpenReport() }
                }
            }
        },
    ) {
        recoveryPanels?.invoke(this)
        setupError?.let { ErrorText(it) }
        gateState.error?.let {
            ErrorText(
                if (gateState.pendingWrite) {
                    "A change is pending. Check unfinished writes above, or on the Calendar or Plan tab, before analysing."
                } else {
                    it
                },
            )
        }
        if (gateState.needsHistory) {
            if (gateState.needsMethod) {
                // Choosing the method starts the browser's record with it, as choosing one records it on the desktop.
                MethodQuestion(
                    null,
                    {
                        if (!lock.isLocked()) {
                            scope.launch(
                                start = CoroutineStart.UNDISPATCHED,
                            ) {
                                gate.confirm(holder.selectedAthleteId, it)
                                // Starting the record leaves the shown analysis without it, so the page analyses again.
                                if (gate.state.value.readyFor(holder.selectedAthleteId)) holder.markStale()
                            }
                        }
                    },
                    enabled =
                        !lock.isLocked() && !gateState.busy,
                )
                Muted(WEB_RECORD_NOTE)
            } else {
                Notice(WEB_RECORD_NOTE) {
                    AppButton(
                        "Continue",
                        {
                            if (!lock.isLocked()) {
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    gate.confirm(holder.selectedAthleteId, null)
                                    // Starting the record leaves the shown analysis without it, so the page analyses again.
                                    if (gate.state.value.readyFor(holder.selectedAthleteId)) holder.markStale()
                                }
                            }
                        },
                        enabled = !lock.isLocked() && !gateState.busy,
                    )
                }
            }
        }
        if (!ready) return@Page
        state.error?.let { ErrorText(it) }
        state.planDetailsNotice?.let { Muted(it) }
        state.notice?.let { Muted(it) }
        if (context != null) {
            if (context.record?.sharedDetailsNotice == true) Muted(PlanDetailsBlock.SHARED_DETAILS_NOTICE)
            WriteRule(athleteName)
            // What this device can't know, said once under the write rule; on a phone folded into one line (G9).
            if (unknown) {
                val notes = "$DESKTOP_SETTINGS_UNKNOWN $DEVICE_TIME_OFF_NOTE $ONE_PLACE_AT_A_TIME"
                if (windowClass.compact) Disclosure(ABOUT_WEB_CHANGES, notes) else Muted(notes)
            }
            if (context.folderId != null && !context.methodKnown && !gate.partialHistory) {
                MethodQuestion(planName, { if (!lock.isLocked()) holder.chooseMethod(it) }, enabled = !lock.isLocked())
            }
            context.calendar?.let { CalendarNotice(it) }
            InjuryRow(context, timeOff, reporting, locked || state.loading || state.writing, isReportCurrent, onCloseReport, onOpenReport)
            context.record?.let { record ->
                GoalRow(record, { if (!lock.isLocked()) holder.setGoal(it) }, enabled = !lock.isLocked() && !state.writing)
            }
        }
        state.result?.let { AcceptResultView(it, athleteName, onViewCalendar) }
        state.revision?.let { CreateResultView(it, athleteName, state.replaced, onViewCalendar = onViewCalendar) }
        // The Realign card stands in for its suggestion, as on the desktop; only the applied plan is realigned where
        // this device keeps only its own writes (its history gate), unless its policy realigns any analysed plan.
        val realignHere =
            realign.takeIf {
                context == null ||
                    context.folderId == null ||
                    context.folderId == context.appliedFolderId ||
                    policy.realignOnNonApplied
            }
        val realignShown = realignHere != null && (realigning.open || realigning.result != null)
        if (context != null && !state.loading) {
            if (realignHere != null) {
                context.suggestions.filter { it.action is SuggestionAction.Realign }.forEach { suggestion ->
                    LaunchedEffect(suggestion.fingerprint, state.selectionEpoch) {
                        realignHere.show(context, suggestion, realignSelectionEpoch(state.selectionEpoch, holder.selectionEpoch))
                    }
                }
            }
            TriageList(
                suggestions = context.suggestions,
                fullyLabelled = context.fullyLabelled,
                actions =
                    SuggestionActions(
                        accept = { if (!lock.isLocked()) holder.accept(it) },
                        reject = { if (!lock.isLocked()) holder.reject(it) },
                        acceptEnabled = !lock.isLocked() && !state.writing,
                        rejectEnabled = !lock.isLocked() && !state.writing,
                        acceptUnavailable = { suggestion ->
                            when {
                                suggestion.action is SuggestionAction.ReviseForAway &&
                                    !policy.acceptsNonApplied &&
                                    !(context.folderId == null || context.folderId == context.appliedFolderId) ->
                                    APPLIED_PLAN_REQUIRED
                                else -> policy.unavailableReason(suggestion, context)
                            }
                        },
                    ),
                onRealign =
                    realignHere?.let { card ->
                        { card.show(context, null, realignSelectionEpoch(state.selectionEpoch, holder.selectionEpoch)) }
                    },
                planShown = context.folderId != null,
                replace = state.replace,
                athleteName = athleteName,
                calendar = context.calendar,
                realign =
                    realignHere?.let { card ->
                        { shown ->
                            if (shown &&
                                realignShown
                            ) {
                                RealignCard(card, athleteName, onViewCalendar)
                            }
                        }
                    },
            )
        } else if (realignShown) {
            RealignCard(realignHere, athleteName, onViewCalendar)
        }
    }
    state.confirming?.let {
        ThresholdConfirm(it, { if (!lock.isLocked()) holder.confirmThreshold() }, holder::cancelThreshold, enabled = !lock.isLocked())
    }
}

/**
 * The athlete's injury or illness, as the row was on both platforms before: an active one with Mark resolved
 * ([onOpenReport]); while [reporting], the form that reports one from a start date or resolves the active one on a
 * date, through [timeOff], which reads its inputs again after the save.
 */
@Composable
private fun InjuryRow(
    context: AnalysisContext,
    timeOff: TimeOffHolder?,
    reporting: Boolean,
    locked: Boolean,
    isCurrent: () -> Boolean,
    onClose: () -> Unit,
    onOpen: () -> Unit,
) {
    if (reporting && timeOff != null) {
        InjuryReportForm(timeOff, context.today, context.activeInjury, locked, isCurrent, onClose)
    } else {
        context.activeInjury?.let { ActiveInjuryNotice(it, enabled = !locked) { if (!locked) onOpen() } }
    }
}

/** The active injury or illness, said once, with the button that opens its resolution form. */
@Composable
internal fun ActiveInjuryNotice(
    activeInjury: InjuryReport,
    enabled: Boolean = true,
    onMarkResolved: () -> Unit,
) {
    Notice(
        "Injury or illness since ${formatDisplayDate(activeInjury.startDate)}: ${activeInjury.note}",
        tone = Tone.ATTENTION,
        icon = AppIcons.Heart,
    ) {
        AppButton("Mark resolved", onMarkResolved, enabled = enabled)
    }
}

/** Whether the header shows the report button: hidden while an injury is active or the form is open. */
@Composable
internal fun SuggestionsReportAction(
    activeInjury: Boolean,
    reporting: Boolean,
    enabled: Boolean = true,
    onReport: () -> Unit,
) {
    if (activeInjury || reporting) return
    if (LocalWindowWidth.current >= Breakpoints.Expanded) {
        AppButton(REPORT_INJURY, onReport, kind = ButtonKind.GHOST, icon = AppIcons.Heart, enabled = enabled)
    } else {
        IconAction(AppIcons.Heart, REPORT_INJURY, onReport, enabled = enabled)
    }
}

/**
 * The report or resolution form: the span's removal confirmation when the injury was removed elsewhere, else the
 * report form (start date, note, injury or illness, availability) or the resolve form (date), which saves through
 * [timeOff] and closes only after a save that left no error. [isCurrent] holds for the athlete and epoch the form
 * opened under.
 */
@Composable
internal fun InjuryReportForm(
    holder: TimeOffHolder,
    today: LocalDate,
    activeInjury: InjuryReport?,
    locked: Boolean,
    isCurrent: () -> Boolean,
    onClose: () -> Unit,
) {
    val state by holder.state.collectAsState()
    val spanState by holder.spans.state.collectAsState()
    val scope = rememberCoroutineScope()
    spanState.removal?.takeIf { it.span.eventId == activeInjury?.calendarEventId }?.let { removal ->
        Panel(Modifier.fillMaxWidth()) {
            SpanRemovalSection(removal, holder.spans) { result ->
                if (isCurrent()) {
                    holder.injuryRemovalFinished(result)
                    onClose()
                }
            }
        }
        return
    }
    state.notice?.let { Notice(it, tone = Tone.ATTENTION) }
    if (activeInjury == null) {
        ReportForm(
            today,
            state.fieldErrors[TimeOffHolder.FIELD_START],
            state.error,
            locked,
            isCurrent,
            { start, note, kind, availability ->
                holder.reportInjury(start, note, today, kind, availability).join()
                val after = holder.state.value
                after.error == null &&
                    after.fieldErrors.isEmpty() &&
                    holder.spans.state.value.editor == null
            },
            onClose,
        )
    } else {
        ResolveForm(
            activeInjury,
            today,
            state.fieldErrors[TimeOffHolder.FIELD_RESOLVED],
            state.error,
            locked,
            isCurrent,
            { date -> holder.resolveInjury(activeInjury, date, today) },
            onClose,
        )
    }
    if (spanState.editor?.unconfirmed != null) {
        AppButton(
            "Check again",
            { scope.launch { holder.checkInjuryAgain()?.join() } },
            enabled = !locked,
        )
    }
}

/** The form that reports an injury or illness from a start date, a note, and whether training stays available. */
@Composable
internal fun ReportForm(
    today: LocalDate,
    startError: String?,
    error: String?,
    locked: Boolean,
    isCurrent: () -> Boolean,
    onReport: suspend (LocalDate, String, SpanKind, Availability) -> Boolean,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var date by remember(today) { mutableStateOf<LocalDate?>(null) }
    var note by remember(today) { mutableStateOf("") }
    var kind by remember(today) { mutableStateOf(SpanKind.INJURED) }
    var availability by remember(today) { mutableStateOf(Availability.NORMAL) }
    var saving by remember(today) { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth()) {
        Text(REPORT_INJURY, Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        Muted("Reporting one pauses quality sessions and adds return-to-run suggestions.")
        val dateField = @Composable { m: Modifier ->
            DateField("Start date", date, { date = it }, { injuryDateSelectable(it, today, null) }, m, error = startError)
        }
        val noteField = @Composable { m: Modifier -> Field("Note", note, { note = it }, m, placeholder = "For example: sore left calf") }
        if (windowClass.compact) {
            // On a phone each field takes the whole width, one under the other.
            dateField(Modifier.fillMaxWidth())
            noteField(Modifier.fillMaxWidth())
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                dateField(Modifier.weight(1f))
                noteField(Modifier.weight(2f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Injury",
                { kind = SpanKind.INJURED },
                kind = if (kind == SpanKind.INJURED) ButtonKind.PRIMARY else ButtonKind.GHOST,
            )
            AppButton("Illness", { kind = SpanKind.SICK }, kind = if (kind == SpanKind.SICK) ButtonKind.PRIMARY else ButtonKind.GHOST)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Keep training available",
                { availability = Availability.NORMAL },
                kind = if (availability == Availability.NORMAL) ButtonKind.PRIMARY else ButtonKind.GHOST,
            )
            AppButton(
                "Mark unavailable",
                { availability = Availability.UNAVAILABLE },
                kind = if (availability == Availability.UNAVAILABLE) ButtonKind.PRIMARY else ButtonKind.GHOST,
            )
        }
        error?.let { ErrorText(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Report",
                {
                    val day = date
                    if (day != null && isCurrent() && !saving) {
                        saving = true
                        scope.launch {
                            try {
                                if (isCurrent() && onReport(day, note.trim(), kind, availability) && isCurrent()) onClose()
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
                kind = ButtonKind.PRIMARY,
                enabled = date != null && !locked && isCurrent() && !saving,
                busy = saving,
            )
            AppButton("Cancel", onClose, kind = ButtonKind.GHOST, enabled = !saving)
        }
    }
}

/** The form that resolves the active injury on a date, through [timeOff]. */
@Composable
internal fun ResolveForm(
    activeInjury: InjuryReport,
    today: LocalDate,
    dateError: String?,
    error: String?,
    locked: Boolean,
    isCurrent: () -> Boolean,
    onResolve: suspend (LocalDate) -> Boolean,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var date by remember(activeInjury, today) { mutableStateOf<LocalDate?>(null) }
    var saving by remember(activeInjury, today) { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth()) {
        Text("Mark resolved", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        Muted("Reporting one pauses quality sessions and adds return-to-run suggestions.")
        DateField(
            "Resolved on",
            date,
            { date = it },
            { injuryDateSelectable(it, today, activeInjury.startDate) },
            error = dateError,
        )
        error?.let { ErrorText(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Resolve",
                {
                    val resolvedOn = date
                    if (resolvedOn != null && isCurrent() && !saving) {
                        saving = true
                        scope.launch {
                            try {
                                if (isCurrent() && onResolve(resolvedOn) && isCurrent()) onClose()
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
                kind = ButtonKind.PRIMARY,
                enabled = date != null && !locked && isCurrent() && !saving,
                busy = saving,
            )
            AppButton("Cancel", onClose, kind = ButtonKind.GHOST, enabled = !saving)
        }
    }
}

/** Whether the date field offers [date]: not after today (SPEC AC 97), and for a resolution not before the injury began. */
internal fun injuryDateSelectable(
    date: LocalDate,
    today: LocalDate,
    injuryStart: LocalDate?,
): Boolean = date <= today && (injuryStart == null || date >= injuryStart)

/**
 * Whether this device writes [suggestion]'s Accept: a workout or calendar edit, a week's trims, the threshold, the
 * goal or an Away revision. A Realign suggestion is written from its Realign card.
 */
internal fun webAccepts(suggestion: Suggestion): Boolean =
    suggestion.writable &&
        (
            !suggestion.calendarWorkout &&
                suggestion.action == SuggestionAction.WorkoutEdit ||
                suggestion.action == null &&
                !suggestion.calendarWorkout &&
                suggestion.targetWorkoutId != null &&
                suggestion.after != null ||
                suggestion.calendarWorkout &&
                suggestion.action == SuggestionAction.CalendarEdit &&
                suggestion.targetWorkoutId != null &&
                suggestion.after != null ||
                suggestion.action == SuggestionAction.TrimWeek &&
                suggestion.weekEdits.any { it.writable } ||
                suggestion.action is SuggestionAction.WriteThreshold ||
                suggestion.action is SuggestionAction.StoreGoal ||
                suggestion.action is SuggestionAction.ReviseForAway
        )
