package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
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
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.Availability
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.formatDisplayDate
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
import com.runningcoach.ui.components.asHeading
import com.runningcoach.ui.theme.Spacing
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/**
 * The suggestions page as a triage list (DESIGN "Suggestions"): the write rule, stated once for [athleteName], and the
 * one method question; then the suggestions that can be accepted, grouped by kind behind a filter row ([triage]), several
 * volume trims as one row, and the advisory rest collapsed under "For information". Each row opens to its card, with
 * Accept and Reject. The Realign card, automatic or opened from an Away card, is [realign]'s (SPEC AC 77, 133); each
 * receipt offers [onViewCalendar].
 */
@Composable
fun SuggestionsScreen(
    holder: SuggestionsHolder,
    realign: RealignHolder,
    athleteName: String? = null,
    onViewCalendar: (() -> Unit)? = null,
    timeOff: TimeOffHolder? = null,
) {
    val state by holder.state.collectAsState()
    val realigning by realign.state.collectAsState()
    // An analysis whose inputs changed on another tab runs again as soon as it is shown.
    LaunchedEffect(state.stale) { holder.analyseIfStale() }
    // Leaving the page drops any confirmation left on it, so nothing out of sight stays ready to write.
    DisposableEffect(holder) { onDispose { holder.cancelThreshold() } }
    val context = state.context
    var reporting by remember { mutableStateOf(false) }
    val planName = analysedPlanName(context, state.selectedFolderId)
    // The plan picker names the plan; the header leaves it out then, so the actions keep their room at 1440 (QA-25).
    val pickerShown = planPickerShown(context)
    Page(
        "Suggestions",
        context = athleteName,
        contextDetail = planName.takeUnless { pickerShown },
        loading = state.loading || state.writing,
        actions = {
            SuggestionsHeaderActions(
                state.analysedAt,
                context,
                state.selectedFolderId,
                { holder.selectFolder(it) },
                { holder.analyse() },
                !state.loading,
            ) {
                if (context?.activeInjury == null && !reporting) {
                    // Below the Expanded width the header keeps only the icon, with its name as the tooltip.
                    if (LocalWindowWidth.current >= Breakpoints.Expanded) {
                        AppButton(REPORT_INJURY, { reporting = true }, kind = ButtonKind.GHOST, icon = AppIcons.Heart)
                    } else {
                        IconAction(AppIcons.Heart, REPORT_INJURY, { reporting = true })
                    }
                }
            }
        },
    ) {
        state.error?.let { ErrorText(it) }
        state.planDetailsNotice?.let { Muted(it) }
        if (context != null) {
            WriteRule(athleteName)
            if (context.folderId != null && !context.methodKnown) MethodQuestion(planName, { holder.chooseMethod(it) })
            if (context.record?.sharedDetailsNotice == true) Muted(PlanDetailsBlock.SHARED_DETAILS_NOTICE)
            context.calendar?.let { CalendarNotice(it) }
        }
        InjuryRow(context?.activeInjury, reporting, { reporting = it }, holder, timeOff)
        context?.record?.let { GoalRow(it, holder) }
        state.result?.let { AcceptResultView(it, athleteName, onViewCalendar) }
        state.revision?.let { CreateResultView(it, athleteName, state.replaced, onViewCalendar = onViewCalendar) }
        val realignShown = realigning.open || realigning.result != null
        if (context != null && !state.loading) {
            // The automatic card is the Realign card, with its race date or options, gate and write; shown again after
            // each analysis, it stays as the user left it for the same layoff.
            context.suggestions.filter { it.action is SuggestionAction.Realign }.forEach { suggestion ->
                LaunchedEffect(suggestion.fingerprint) { realign.show(context, suggestion) }
            }
            val onRealign: () -> Unit = { realign.show(context, null) }
            TriageList(
                context.suggestions,
                context.fullyLabelled,
                SuggestionActions({ holder.accept(it) }, { holder.reject(it) }, !state.writing),
                onRealign,
                context.folderId != null,
                state.replace,
                athleteName,
                context.calendar,
            ) { showRealign ->
                if (showRealign && realignShown) RealignCard(realign, athleteName, onViewCalendar)
            }
        } else if (realignShown) {
            RealignCard(realign, athleteName, onViewCalendar)
        }
    }
    state.confirming?.let { ThresholdConfirm(it, { holder.confirmThreshold() }, holder::cancelThreshold) }
}

/**
 * The athlete's injury or illness, compact: an active one with Mark resolved; while [reporting], the form that reports
 * one from a start date or resolves the active one on a date, neither after today. Report sits in the page header.
 */
@Composable
internal fun InjuryRow(
    active: InjuryReport?,
    reporting: Boolean,
    setReporting: (Boolean) -> Unit,
    holder: SuggestionsHolder,
    timeOff: TimeOffHolder?,
) {
    val date = remember { mutableStateOf<LocalDate?>(null) }
    var note by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(SpanKind.INJURED) }
    var availability by remember { mutableStateOf(Availability.NORMAL) }
    var saving by remember(active, reporting) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val spanState =
        timeOff
            ?.spans
            ?.state
            ?.collectAsState()
            ?.value
    val timeOffState =
        timeOff
            ?.state
            ?.collectAsState()
            ?.value
    val writeError = timeOffState?.error ?: spanState?.editor?.error
    if (!reporting) {
        if (active != null) {
            Notice(
                "Injury or illness since ${formatDisplayDate(active.startDate)}: ${active.note}",
                tone = Tone.ATTENTION,
                icon = AppIcons.Heart,
            ) {
                AppButton("Mark resolved", { setReporting(true) }, enabled = timeOff != null)
            }
        }
        writeError?.let { ErrorText(it) }
        return
    }
    if (spanState?.removal != null && timeOff != null && spanState.removal.span.eventId == active?.calendarEventId) {
        Panel(Modifier.fillMaxWidth()) {
            SpanRemovalSection(spanState.removal, timeOff.spans) { result ->
                timeOff.injuryRemovalFinished(result)
                date.value = null
                note = ""
                setReporting(false)
            }
        }
        return
    }
    Panel(Modifier.fillMaxWidth()) {
        Text(if (active == null) REPORT_INJURY else "Mark resolved", Modifier.asHeading(), style = MaterialTheme.typography.titleSmall)
        Muted("Reporting one pauses quality sessions and adds return-to-run suggestions.")
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            DateField(
                if (active == null) "Start date" else "Resolved on",
                date.value,
                { date.value = it },
                holder::injuryDateSelectable,
                Modifier.weight(1f),
            )
            if (active == null) Field("Note", note, { note = it }, Modifier.weight(2f), placeholder = "For example: sore left calf")
        }
        if (active == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                AppButton(
                    "Injury",
                    { kind = SpanKind.INJURED },
                    kind =
                        if (kind ==
                            SpanKind.INJURED
                        ) {
                            ButtonKind.PRIMARY
                        } else {
                            ButtonKind.GHOST
                        },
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
        }
        timeOffState?.notice?.let { Notice(it, tone = Tone.ATTENTION) }
        writeError?.let { ErrorText(it) }
        if (spanState?.editor?.unconfirmed != null && timeOff != null) {
            AppButton("Check again", { scope.launch { timeOff.checkInjuryAgain()?.join() } }, enabled = !saving)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            AppButton(
                if (active == null) "Report" else "Resolve",
                {
                    val day = date.value
                    if (day != null && timeOff != null && !saving) {
                        saving = true
                        scope.launch {
                            try {
                                if (active ==
                                    null
                                ) {
                                    timeOff
                                        .reportInjury(
                                            day,
                                            note.trim(),
                                            holder.state.value.context
                                                ?.today ?: day,
                                            kind,
                                            availability,
                                        ).join()
                                } else {
                                    timeOff
                                        .resolveInjury(
                                            active,
                                            day,
                                            holder.state.value.context
                                                ?.today ?: day,
                                        )
                                }
                                val after = timeOff.spans.state.value.editor
                                val failed =
                                    timeOff.state.value.error != null ||
                                        timeOff.spans.state.value.removal != null ||
                                        after?.error != null ||
                                        after?.fieldErrors?.isNotEmpty() == true
                                if (!failed) {
                                    date.value = null
                                    note = ""
                                    setReporting(false)
                                }
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
                kind = ButtonKind.PRIMARY,
                enabled = date.value != null && timeOff != null && !saving && spanState?.editor?.unconfirmed == null,
                busy = saving,
            )
            AppButton("Cancel", { setReporting(false) }, kind = ButtonKind.GHOST, enabled = !saving)
        }
    }
}

/** [GoalRow] saving with [holder]. */
@Composable
internal fun GoalRow(
    record: PlanRecord,
    holder: SuggestionsHolder,
) = GoalRow(record, { holder.setGoal(it) })
