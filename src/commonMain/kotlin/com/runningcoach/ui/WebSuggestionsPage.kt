package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import com.runningcoach.app.valueChange
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.theme.Spacing
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WebSuggestionsPage(
    holder: WebSuggestionsHolder,
    setup: WebGeneratorSetupState,
    athleteId: String,
    locked: Boolean,
    refresh: Int,
    onConfirmHistory: (MethodId?) -> Unit,
    onReload: () -> Unit,
) = WebSuggestionsPage(
    holder,
    setup,
    athleteId,
    locked,
    null,
    false,
    { false },
    {},
    refresh,
    onConfirmHistory,
    onReload,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WebSuggestionsPage(
    holder: WebSuggestionsHolder,
    setup: WebGeneratorSetupState,
    athleteId: String,
    locked: Boolean,
    timeOff: TimeOffHolder?,
    reporting: Boolean,
    isReportCurrent: () -> Boolean,
    onCloseReport: () -> Unit,
    refresh: Int,
    onConfirmHistory: (MethodId?) -> Unit,
    onReload: () -> Unit,
    onOpenReport: () -> Unit = {},
) {
    val state by holder.state.collectAsState()
    var method by remember(athleteId, setup.folderId) { mutableStateOf<MethodId?>(null) }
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
        Muted("RunningCoach on the web keeps its own record in this browser; changes made elsewhere aren't known here.")
        if (setup.needsMethod) {
            Muted(methodQuestion(null))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                MethodId.entries.forEach { choice ->
                    AppButton(choice.displayName, { method = choice }, enabled = !locked)
                }
            }
            method?.let { Muted("Selected: ${it.displayName}") }
        }
        AppButton("Continue", { onConfirmHistory(method) }, enabled = !locked && (!setup.needsMethod || method != null))
    }
    if (setup.athleteId != athleteId || !setup.ready) {
        if (setup.athleteId == athleteId && setup.pendingWrite) {
            AppButton("Analyse again", onReload, enabled = !locked && !setup.busy)
        }
        return
    }
    Muted(DESKTOP_SETTINGS_UNKNOWN)
    Muted(WEB_TIME_OFF_NOTE)
    Muted("Edit a plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.")
    AppButton("Analyse again", onReload, enabled = !locked && !state.loading && !state.writing)
    state.error?.let { ErrorText(it) }
    state.notice?.let { Muted(it) }
    state.result?.let { AcceptResultView(it) }
    if (state.athleteId != athleteId) return
    if (state.loading) Muted("Analysing…")
    val context = state.context ?: return
    var previousActiveInjury by remember(holder, athleteId) { mutableStateOf(context.activeInjury) }
    LaunchedEffect(context.activeInjury) {
        if (previousActiveInjury != context.activeInjury && context.activeInjury != null && reporting) onCloseReport()
        previousActiveInjury = context.activeInjury
    }
    if (reporting && timeOff != null) {
        InjuryReportForm(
            timeOff,
            context.today,
            context.activeInjury,
            locked || state.loading || state.writing,
            isReportCurrent,
            onCloseReport,
        )
    } else {
        context.activeInjury?.let { WebSuggestionsActiveInjury(it, onOpenReport) }
    }
    context.record?.takeIf { record -> PlanType.entries.firstOrNull { it.name == record.planType }?.hasRace == true }?.let { record ->
        var editing by remember(athleteId, record.folderId) { mutableStateOf(false) }
        var text by remember(athleteId, record.folderId, record.goalTimeSec) {
            mutableStateOf(record.goalTimeSec?.let { formatDuration(it.toLong()) }.orEmpty())
        }
        Panel(Modifier.fillMaxWidth()) {
            Text("Race goal", style = MaterialTheme.typography.titleSmall)
            if (editing) {
                Field("Goal time", text, { text = it }, placeholder = RACE_TIME_PLACEHOLDER, error = goalTimeError(text))
                val seconds = parseGoalTime(text)
                AppButton(
                    "Save goal",
                    {
                        seconds?.let(holder::setGoal)
                        editing = false
                    },
                    enabled = seconds != null && !locked && !state.writing,
                )
                AppButton("Cancel", { editing = false })
            } else {
                Muted(record.goalTimeSec?.let { formatDuration(it.toLong()) } ?: "No race goal is set for this plan.")
                AppButton(if (record.goalTimeSec == null) "Set goal" else "Edit goal", { editing = true }, enabled = !locked)
            }
        }
    }
    if (context.suggestions.isEmpty()) Muted(noSuggestionsText(context.folderId != null, context.calendar))
    context.suggestions.forEach { suggestion ->
        Panel(Modifier.fillMaxWidth()) {
            val title = cardTitle(suggestion, LocalUnits.current)
            Text(title, style = MaterialTheme.typography.titleSmall)
            Muted(suggestionMeta(suggestion, onCard = true))
            Text(suggestion.reason)
            if (suggestion.before != null && suggestion.after != null) DiffView(suggestion)
            if (suggestion.planDiff.isNotEmpty()) PlanDiffChips(suggestion.planDiff, "Date")
            suggestion.threshold?.let { ThresholdBasisView(it) }
            if (suggestion.before == null &&
                suggestion.after == null &&
                suggestion.threshold == null &&
                (suggestion.currentValue != null || suggestion.proposedValue != null) &&
                title != valueChange(suggestion)
            ) {
                Text(valueChange(suggestion))
            }
            suggestion.notes.forEach { Muted(it) }
            if (suggestion.calendarWorkout) {
                Muted(if (suggestion.weekEdits.isEmpty()) CALENDAR_CARD_NOTE else CALENDAR_WEEK_CARD_NOTE)
            }
            Muted(suggestion.citation)
            if (!suggestion.writable) Notice(advisoryNotice(suggestion), transparent = true)
            val supported =
                suggestion.writable &&
                    (
                        !suggestion.calendarWorkout &&
                            suggestion.action == SuggestionAction.WorkoutEdit ||
                            suggestion.action == null &&
                            !suggestion.calendarWorkout &&
                            suggestion.targetWorkoutId != null &&
                            suggestion.after != null ||
                            suggestion.action is SuggestionAction.WriteThreshold ||
                            suggestion.action is SuggestionAction.StoreGoal
                    )
            if (supported) {
                AppButton("Accept", { holder.accept(suggestion) }, enabled = !locked && !state.writing)
            } else if (suggestion.writable) {
                Muted("Accept this suggestion in the desktop app.")
            }
            AppButton(if (suggestion.writable) "Reject" else "Dismiss", { holder.reject(suggestion) }, enabled = !locked && !state.writing)
        }
    }
    state.confirming?.let {
        ThresholdConfirm(it, { if (!locked) holder.confirmThreshold() }, holder::cancelThreshold)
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
private fun InjuryReportForm(
    holder: TimeOffHolder,
    today: LocalDate,
    activeInjury: InjuryReport?,
    locked: Boolean,
    isCurrent: () -> Boolean,
    onClose: () -> Unit,
) {
    val state by holder.state.collectAsState()
    if (activeInjury == null) {
        WebSuggestionsReportForm(
            today,
            state.fieldErrors[TimeOffHolder.FIELD_START],
            state.error,
            locked,
            isCurrent,
            { start, note ->
                holder.reportInjury(start, note, today).join()
                val after = holder.state.value
                after.error == null && after.fieldErrors[TimeOffHolder.FIELD_START] == null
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
            { date ->
                holder.resolveInjury(activeInjury.startDate, date, today).join()
                val after = holder.state.value
                after.error == null && after.fieldErrors[TimeOffHolder.FIELD_RESOLVED] == null
            },
            onClose,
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
        Text("Mark resolved", style = MaterialTheme.typography.titleSmall)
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
    onReport: suspend (LocalDate, String) -> Boolean,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var date by remember(today) { mutableStateOf<LocalDate?>(null) }
    var note by remember(today) { mutableStateOf("") }
    var saving by remember(today) { mutableStateOf(false) }
    Panel(Modifier.fillMaxWidth()) {
        Text(REPORT_INJURY, style = MaterialTheme.typography.titleSmall)
        Muted("Reporting one pauses quality sessions and adds return-to-run suggestions.")
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            DateField(
                "Start date",
                date,
                { date = it },
                { injuryDateSelectable(it, today, null) },
                Modifier.weight(1f),
                error = startError,
            )
            Field("Note", note, { note = it }, Modifier.weight(2f), placeholder = "For example: sore left calf")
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
                                if (isCurrent() && onReport(start, note.trim()) && isCurrent()) onClose()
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
