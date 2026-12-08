package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.runningcoach.app.valueChange
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.parseGoalTime
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.theme.Spacing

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
    athleteName: String? = null,
    realign: RealignHolder? = null,
    onViewCalendar: () -> Unit = {},
) {
    val state by holder.state.collectAsState()
    val realigning by realign?.state?.collectAsState() ?: remember { mutableStateOf(RealignState()) }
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
    state.revision?.let { CreateResultView(it, athleteName, state.replaced, onViewCalendar = onViewCalendar) }
    if (state.athleteId != athleteId) return
    if (state.loading) Muted("Analysing…")
    val context = state.context ?: return
    if (realign != null) {
        context.suggestions.filter { it.action is SuggestionAction.Realign }.forEach { suggestion ->
            val epoch = state.selectionEpoch
            LaunchedEffect(suggestion.fingerprint, epoch) {
                if (epoch != null) realign.show(context, suggestion, epoch)
            }
        }
    }
    if (realign != null && (realigning.open || realigning.result != null)) RealignCard(realign, athleteName, onViewCalendar)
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
    context.suggestions
        .filterNot { realign != null && it.action is SuggestionAction.Realign }
        .forEach { suggestion ->
            Panel(Modifier.fillMaxWidth()) {
                val title = cardTitle(suggestion, LocalUnits.current)
                Text(title, style = MaterialTheme.typography.titleSmall)
                Muted(suggestionMeta(suggestion, onCard = true))
                Text(suggestion.reason)
                if (suggestion.before != null && suggestion.after != null) DiffView(suggestion)
                if (suggestion.planDiff.isNotEmpty()) {
                    val realignAction =
                        if (realign != null) {
                            awayRealignAction(suggestion) {
                                state.selectionEpoch?.let { realign.show(context, null, it) }
                            }
                        } else {
                            null
                        }
                    AwayCardBody(suggestion, realignAction)
                }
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
                val revising = suggestion.writable && suggestion.action is SuggestionAction.ReviseForAway
                val supported =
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
                                revising
                        )
                if (revising) ApplyRewrites(state.replace, athleteName)
                if (supported) {
                    AppButton(
                        if (revising) "Apply" else "Accept",
                        { holder.accept(suggestion) },
                        enabled = !locked && !state.writing && (!revising || state.replace?.prompt != null),
                    )
                } else if (suggestion.writable) {
                    Muted("Accept this suggestion in the desktop app.")
                }
                AppButton(
                    if (suggestion.writable) "Reject" else "Dismiss",
                    { holder.reject(suggestion) },
                    enabled = !locked && !state.writing,
                )
            }
        }
    state.confirming?.let {
        ThresholdConfirm(it, { if (!locked) holder.confirmThreshold() }, holder::cancelThreshold)
    }
}
