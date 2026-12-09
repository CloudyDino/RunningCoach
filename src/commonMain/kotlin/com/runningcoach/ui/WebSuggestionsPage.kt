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
import com.runningcoach.domain.MethodId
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
 * The web's Suggestions page, laid out as the desktop's ([SuggestionsScreen]): the header with when the analysis finished,
 * the plan picker and Analyse again; the write rule; the method question; the race goal; and the triage list, each row
 * opening to its card. [recovery] shows the unfinished writes to check first. Until the browser keeps a record of the
 * applied plan ([setup]), the page asks to start one ([onConfirmHistory]), naming the method when none is known; Accept
 * is offered only for what the web writes, including library edits to a picked non-applied plan. While [reporting], [timeOff] reports or resolves
 * the athlete's injury or illness in the desktop's place ([InjuryRow]); [onOpenReport] and [onCloseReport] open and close
 * the form, kept only while [isReportCurrent].
 */
@Composable
internal fun WebSuggestionsPage(
    holder: WebSuggestionsHolder,
    setup: WebGeneratorSetupState,
    athleteId: String,
    locked: Boolean,
    refresh: Int,
    onConfirmHistory: (MethodId?) -> Unit,
    onReload: () -> Unit,
    athleteName: String? = null,
    realign: RealignHolder? = null,
    onViewCalendar: (() -> Unit)? = null,
    timeOff: TimeOffHolder? = null,
    reporting: Boolean = false,
    isReportCurrent: () -> Boolean = { false },
    onCloseReport: () -> Unit = {},
    onOpenReport: () -> Unit = {},
    recovery: @Composable ColumnScope.() -> Unit = {},
) {
    val state by holder.state.collectAsState()
    val realigning by realign?.state?.collectAsState() ?: remember { mutableStateOf(RealignState()) }
    DisposableEffect(holder, athleteId) { onDispose { holder.cancelThreshold() } }
    LaunchedEffect(holder, athleteId, holder.selectionEpoch, setup.ready, setup.busy, refresh) {
        if (setup.athleteId == athleteId &&
            setup.ready &&
            !setup.busy &&
            !state.writing
        ) {
            holder.load()
        }
    }
    val ready = setup.athleteId == athleteId && setup.ready
    val context = state.context.takeIf { ready && state.athleteId == athleteId }
    val planName = analysedPlanName(context, state.picked)
    Page(
        AppTab.SUGGESTIONS.title,
        context = athleteName,
        contextDetail = planName.takeUnless { planPickerShown(context) },
        loading = state.loading || state.writing || setup.busy,
        actions = {
            SuggestionsHeaderActions(
                state.analysedAt.takeIf { context != null },
                context,
                state.picked,
                { if (!locked) holder.selectFolder(it) },
                // As before, through the setup check and the page refresh, which also check the threshold recovery.
                onReload,
                !locked && !state.loading && !state.writing && !setup.busy,
                pickerEnabled = !locked && !state.loading && !state.writing,
            ) {
                // As on the desktop, Report sits in the header once the selected athlete's analysis is shown.
                if (context != null && timeOff != null && state.selectionEpoch == holder.selectionEpoch) {
                    WebSuggestionsReportAction(context.activeInjury != null, reporting) { if (!locked) onOpenReport() }
                }
            }
        },
    ) {
        recovery()
        setup.error?.let {
            ErrorText(
                if (setup.pendingWrite) {
                    "A change is pending. Check unfinished writes above, or on the Calendar or Plan tab, before analysing."
                } else {
                    it
                },
            )
        }
        if (setup.athleteId == athleteId && setup.needsHistory) {
            if (setup.needsMethod) {
                // Choosing the method starts the browser's record with it, as choosing one records it on the desktop.
                MethodQuestion(null, { if (!locked) onConfirmHistory(it) }, enabled = !locked && !setup.busy)
                Muted(WEB_RECORD_NOTE)
            } else {
                Notice(WEB_RECORD_NOTE) {
                    AppButton("Continue", { if (!locked) onConfirmHistory(null) }, enabled = !locked && !setup.busy)
                }
            }
        }
        if (!ready) return@Page
        state.error?.let { ErrorText(it) }
        state.notice?.let { Muted(it) }
        if (context != null) {
            if (context.record?.sharedDetailsNotice == true) Muted(PlanDetailsBlock.SHARED_DETAILS_NOTICE)
            WriteRule(athleteName)
            // What the web can't know, said once under the write rule; on a phone folded into one line (G9).
            val unknown = "$DESKTOP_SETTINGS_UNKNOWN $WEB_TIME_OFF_NOTE $ONE_PLACE_AT_A_TIME"
            if (windowClass.compact) Disclosure(ABOUT_WEB_CHANGES, unknown) else Muted(unknown)
            context.calendar?.let { CalendarNotice(it) }
            InjuryRow(context, timeOff, reporting, locked || state.loading || state.writing, isReportCurrent, onCloseReport, onOpenReport)
            context.record?.let { record ->
                GoalRow(record, { if (!locked) holder.setGoal(it) }, enabled = !locked && !state.writing)
            }
        }
        state.result?.let { AcceptResultView(it, athleteName, onViewCalendar) }
        state.revision?.let { CreateResultView(it, athleteName, state.replaced, onViewCalendar = onViewCalendar) }
        // The Realign card stands in for its suggestion, as on the desktop; only the applied plan is realigned here.
        val realignHere = realign.takeIf { context == null || context.showsAppliedPlan }
        val realignShown = realignHere != null && (realigning.open || realigning.result != null)
        val epoch = state.selectionEpoch
        if (context != null && !state.loading) {
            if (realignHere != null && epoch != null) {
                context.suggestions.filter { it.action is SuggestionAction.Realign }.forEach { suggestion ->
                    LaunchedEffect(suggestion.fingerprint, epoch) { realignHere.show(context, suggestion, epoch) }
                }
            }
            TriageList(
                context.suggestions,
                context.fullyLabelled,
                SuggestionActions(
                    { if (!locked) holder.accept(it) },
                    { if (!locked) holder.reject(it) },
                    acceptEnabled = !locked && !state.writing,
                    rejectEnabled = !locked && !state.writing,
                    acceptUnavailable = { suggestion ->
                        when {
                            !context.showsAppliedPlan && suggestion.action is SuggestionAction.ReviseForAway -> APPLIED_PLAN_REQUIRED
                            !webAccepts(suggestion) -> ACCEPT_ON_DESKTOP
                            else -> null
                        }
                    },
                ),
                realignHere?.let { holder -> { epoch?.let { holder.show(context, null, it) } } },
                context.folderId != null,
                state.replace,
                athleteName,
                context.calendar,
                realignHere?.let { holder ->
                    { shown -> if (shown && realignShown) RealignCard(holder, athleteName, onViewCalendar) }
                },
            )
        } else if (realignShown) {
            RealignCard(realignHere, athleteName, onViewCalendar)
        }
    }
    state.confirming?.let {
        ThresholdConfirm(it, { if (!locked) holder.confirmThreshold() }, holder::cancelThreshold)
    }
}

/**
 * Whether the web writes [suggestion]'s Accept: a workout or calendar edit, a week's trims, the threshold, the goal or an
 * Away revision. A Realign suggestion is written from its Realign card.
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

/**
 * The athlete's injury or illness, as the desktop's row: an active one with Mark resolved ([onOpenReport]); while
 * [reporting], the form that reports one or resolves the active one. A new analysis that shows an injury closes a report
 * form left open ([onCloseReport]).
 */
@Composable
private fun InjuryRow(
    context: AnalysisContext,
    timeOff: TimeOffHolder?,
    reporting: Boolean,
    locked: Boolean,
    isReportCurrent: () -> Boolean,
    onCloseReport: () -> Unit,
    onOpenReport: () -> Unit,
) {
    var previousActiveInjury by remember { mutableStateOf(context.activeInjury) }
    LaunchedEffect(context.activeInjury) {
        if (previousActiveInjury != context.activeInjury && context.activeInjury != null && reporting) onCloseReport()
        previousActiveInjury = context.activeInjury
    }
    if (reporting && timeOff != null) {
        InjuryReportForm(timeOff, context.today, context.activeInjury, locked, isReportCurrent, onCloseReport)
    } else {
        context.activeInjury?.let { WebSuggestionsActiveInjury(it) { if (!locked) onOpenReport() } }
    }
}

@Composable
internal fun WebSuggestionsActiveInjury(
    activeInjury: InjuryReport,
    onMarkResolved: () -> Unit,
) {
    Notice(
        "Injury or illness since ${formatDisplayDate(activeInjury.startDate)}: ${activeInjury.note}",
        tone = Tone.ATTENTION,
        icon = AppIcons.Heart,
    ) {
        AppButton("Mark resolved", onMarkResolved)
    }
}

internal fun injuryDateSelectable(
    date: LocalDate,
    today: LocalDate,
    injuryStart: LocalDate?,
): Boolean = date <= today && (injuryStart == null || date >= injuryStart)

@Composable
internal fun WebSuggestionsReportAction(
    activeInjury: Boolean,
    reporting: Boolean,
    onReport: () -> Unit,
) {
    if (activeInjury || reporting) return
    if (LocalWindowWidth.current >= Breakpoints.Expanded) {
        AppButton(REPORT_INJURY, onReport, kind = ButtonKind.GHOST, icon = AppIcons.Heart)
    } else {
        IconAction(AppIcons.Heart, REPORT_INJURY, onReport)
    }
}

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
        WebSuggestionsReportForm(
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
        WebSuggestionsResolveForm(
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

@Composable
internal fun WebSuggestionsResolveForm(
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
                    if (resolvedOn != null && isCurrent()) {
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

@Composable
internal fun WebSuggestionsReportForm(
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
            AppButton("Injury", { kind = SpanKind.INJURED }, kind = if (kind == SpanKind.INJURED) ButtonKind.PRIMARY else ButtonKind.GHOST)
            AppButton("Illness", { kind = SpanKind.SICK }, kind = if (kind == SpanKind.SICK) ButtonKind.PRIMARY else ButtonKind.GHOST)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Keep training available",
                { availability = Availability.NORMAL },
                kind =
                    if (availability ==
                        Availability.NORMAL
                    ) {
                        ButtonKind.PRIMARY
                    } else {
                        ButtonKind.GHOST
                    },
            )
            AppButton(
                "Mark unavailable",
                { availability = Availability.UNAVAILABLE },
                kind =
                    if (availability ==
                        Availability.UNAVAILABLE
                    ) {
                        ButtonKind.PRIMARY
                    } else {
                        ButtonKind.GHOST
                    },
            )
        }
        error?.let { ErrorText(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                "Report",
                {
                    val start = date
                    if (start != null && isCurrent()) {
                        saving = true
                        scope.launch {
                            try {
                                if (isCurrent() && onReport(start, note.trim(), kind, availability) && isCurrent()) onClose()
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
