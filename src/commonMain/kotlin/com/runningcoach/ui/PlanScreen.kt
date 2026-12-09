package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.MethodId
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Disclosure
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.theme.Spacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The plan builder on every platform: form and anchors beside the read-only preview, its write actions in the footer, and
 * Realign's card above them while the applied plan can be realigned (SPEC AC 226, 227). Where [gate] checks this device's
 * plan history, the builder shows once the selected athlete's is ready, after a prompt to start keeping it, and says
 * what this device can't know; [recovery]'s unfinished plan writes show above it. Nothing changes while [lock] holds.
 * [reloads] counts the changes made elsewhere, each of which reads Realign again; each receipt offers [onViewCalendar];
 * leaving the page drops any replace prompt left on it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlanScreen(
    holder: SharedGeneratorHolder,
    gate: PlanHistoryGate,
    recovery: PlanRecovery,
    realign: RealignHolder,
    selected: StateFlow<String>,
    nameOf: (String) -> String,
    lock: LockState,
    scope: CoroutineScope,
    onViewCalendar: () -> Unit,
    reloads: Int = 0,
) {
    val athleteId by selected.collectAsState()
    val athleteName = nameOf(athleteId)
    val state by holder.state.collectAsState()
    val gateState by gate.state.collectAsState()
    val recoveryState by recovery.state.collectAsState()
    val realigning by realign.state.collectAsState()
    val locked = lock.locked()
    // Whether the athlete's history is ready, through any check of it still running, and whether the builder may act now.
    val historyReady = gateState.ready && (gateState.athleteId == null || gateState.athleteId == athleteId)
    val ready = gateState.readyFor(athleteId)
    var method by remember(athleteId, gateState.folderId) { mutableStateOf<MethodId?>(null) }

    fun act(block: suspend () -> Unit) {
        if (!lock.isLocked()) scope.launch(start = CoroutineStart.UNDISPATCHED) { block() }
    }

    // [block] for the athlete shown, then their history and unfinished writes read again while they stay selected.
    fun actThenRefresh(block: suspend () -> Unit) =
        act {
            block()
            if (selected.value == athleteId) {
                recovery.refresh(athleteId, preserveFeedback = true)
                gate.refresh(athleteId)
            }
        }

    DisposableEffect(holder) { onDispose { holder.declineReplace() } }
    LaunchedEffect(gate, athleteId) { inScope(scope) { gate.refresh(athleteId) } }
    LaunchedEffect(recovery, athleteId) { inScope(scope) { recovery.refresh(athleteId) } }
    // A plan this screen applies, or a change made elsewhere, may change what can be realigned.
    LaunchedEffect(realign, historyReady, state.result, reloads) { if (historyReady) inScope(scope) { realign.refresh() } }
    Page(
        "New plan",
        context = "for $athleteName",
        loading = gateState.busy || state.loading,
        actions = {
            // Wrapped where the header is narrow, never cut short; a phone's top bar wraps its actions under the title (G5).
            Muted("Uses $LOOKBACK_WEEKS weeks of history")
            RealignAction(realign, realigning.copy(enabled = ready && realigning.enabled))
            IconAction(
                AppIcons.Refresh,
                "Reload athlete data",
                { if (ready) holder.load() else act { gate.refresh(athleteId) } },
                enabled = !locked && !gateState.busy && !state.loading && !state.writing,
            )
        },
        footer = planActionBar(state.copy(writing = state.writing || locked), holder).takeIf { ready },
    ) {
        PlanRecoveryPanel(
            recoveryState.copy(busy = recoveryState.busy || locked),
            athleteId,
            nameOf,
            { id, pendingAthlete, retry -> actThenRefresh { recovery.check(id, pendingAthlete, retry) } },
            { id, pendingAthlete -> actThenRefresh { recovery.abandon(id, pendingAthlete) } },
        )
        if (ready) state.error?.let { ErrorText(it) }
        if (realigning.open || realigning.result != null) RealignCard(realign, athleteName, onViewCalendar)
        gateState.error?.let { ErrorText(it) }
        if (gateState.athleteId == athleteId && gateState.needsHistory) {
            Muted(
                "RunningCoach on the web keeps its own record of changes in this browser. Changes made in the desktop app, or before this browser's data was cleared, aren't known here.",
            )
            Muted(ONE_PLACE_AT_A_TIME)
            if (gateState.needsMethod) {
                Muted(methodQuestion(null))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                    MethodId.entries.forEach { choice ->
                        AppButton(choice.displayName, { method = choice }, enabled = !locked && !gateState.busy)
                    }
                }
                method?.let { Muted("Selected: ${it.displayName}") }
                Muted(DESKTOP_SETTINGS_UNKNOWN)
            }
            AppButton(
                "Continue",
                { act { gate.confirm(athleteId, method) } },
                enabled = !locked && !gateState.busy && (!gateState.needsMethod || method != null),
            )
        }
        if (ready) {
            if (gate.partialHistory) {
                // On a phone what this device can't know folds into one line (G9).
                if (windowClass.compact) {
                    Disclosure(ABOUT_WEB_CHANGES, "$ONE_PLACE_AT_A_TIME $DESKTOP_SETTINGS_UNKNOWN")
                } else {
                    Muted(ONE_PLACE_AT_A_TIME)
                    Muted(DESKTOP_SETTINGS_UNKNOWN)
                }
            }
            val stack = LocalWindowWidth.current < Breakpoints.Expanded
            val displayState = state.copy(writing = state.writing || locked)
            Split(stack, 5f, 6f, { FormCard(displayState, holder) }, {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                    PreviewCard(displayState, holder, athleteName) { if (!lock.isLocked()) onViewCalendar() }
                }
            })
        }
    }
    if (ready) {
        state.replacePrompt?.let { info ->
            PlanReplacePrompt(info, newPlanReview(state.preview, athleteName), locked, {
                if (!lock.isLocked()) holder.confirmReplace()
            }, holder::declineReplace)
        }
    }
}

/** The review before a new plan replaces the applied one, [info]'s; while a save holds the lock, Apply is disabled (Q1). */
@Composable
internal fun PlanReplacePrompt(
    info: ReplaceInfo,
    review: ReplaceReview,
    locked: Boolean,
    onConfirm: () -> Unit,
    onDecline: () -> Unit,
) = ReplacePlanDialog(info, NEW_PLAN_REPLACES, onConfirm, onDecline, review, confirmEnabled = !locked)

/** Runs [block] in the session's [scope], cancelled should the composition awaiting it leave first. */
private suspend fun inScope(
    scope: CoroutineScope,
    block: suspend () -> Unit,
) {
    val job = scope.async { block() }
    try {
        job.await()
    } finally {
        job.cancel()
    }
}
