package com.runningcoach.ui

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice

/** Said in place of Accept on a card the web doesn't write. */
internal const val ACCEPT_ON_DESKTOP = "Accept this suggestion in the desktop app."

/** Said in place of Accept on a card of a plan picked that isn't applied to the athlete's calendar. */
internal const val ACCEPT_APPLIED_ONLY = "Accept suggestions for a plan that isn't applied in the desktop app."

/** Said once on the web's Suggestions page, as a write elsewhere between its check and its save may be overwritten. */
internal const val ONE_PLACE_AT_A_TIME =
    "Edit a plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten."

/** Said until the browser keeps its own record of the applied plan's changes. */
internal const val WEB_RECORD_NOTE =
    "RunningCoach on the web keeps its own record in this browser; changes made elsewhere aren't known here."

/**
 * The web's Suggestions page, laid out as the desktop's ([SuggestionsScreen]): the header with when the analysis finished,
 * the plan picker and Analyse again; the write rule; the method question; the race goal; and the triage list, each row
 * opening to its card. [recovery] shows the unfinished writes to check first. Until the browser keeps a record of the
 * applied plan ([setup]), the page asks to start one ([onConfirmHistory]), naming the method when none is known; Accept
 * is offered only for what the web writes, and only on the applied plan.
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
            )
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
            WriteRule(athleteName)
            // What the web can't know, said once under the write rule.
            Muted("$DESKTOP_SETTINGS_UNKNOWN $WEB_TIME_OFF_NOTE $ONE_PLACE_AT_A_TIME")
            context.calendar?.let { CalendarNotice(it) }
            context.record?.let { record ->
                GoalRow(record, { if (!locked) holder.setGoal(it) }, enabled = !locked && !state.writing && context.showsAppliedPlan)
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
                            !context.showsAppliedPlan -> ACCEPT_APPLIED_ONLY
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
