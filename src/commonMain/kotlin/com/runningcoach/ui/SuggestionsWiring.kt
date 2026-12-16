package com.runningcoach.ui

import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop

internal suspend fun followSuggestionWrites(
    suggestions: SuggestionsHolder,
    events: AppEvents,
) {
    suggestions.changes.drop(1).collect { events.emit(AppEvent.SuggestionWritten) }
}

internal fun realignSelectionEpoch(
    stateEpoch: Long?,
    holderEpoch: Long,
): Long = stateEpoch ?: holderEpoch

internal fun suggestionsRecoveryLock(busy: StateFlow<Boolean>): LockSource<Boolean> = LockSource(busy, { it })

internal data class SuggestionsAvailability(
    val contentReady: Boolean,
    val loading: Boolean,
)

internal fun suggestionsAvailability(
    gateReady: Boolean,
    setupIsCurrent: Boolean,
    holderLoading: Boolean,
    gateBusy: Boolean,
    recoveryBusy: Boolean,
): SuggestionsAvailability =
    SuggestionsAvailability(
        contentReady = gateReady && setupIsCurrent,
        loading = holderLoading || gateBusy || recoveryBusy,
    )

internal suspend fun refreshSuggestionsSetup(
    gate: PlanHistoryGate,
    recovery: SuggestionsRecovery,
    athleteId: String,
    selectionIsCurrent: () -> Boolean,
    onReady: () -> Unit,
) {
    gate.refresh(athleteId)
    recovery.refresh()
    if (selectionIsCurrent()) onReady()
}

internal suspend fun afterSuggestionsRecoveryAction(
    action: suspend () -> Unit,
    selectionIsCurrent: () -> Boolean,
    refresh: suspend () -> Unit,
    markStale: () -> Unit,
    markStaleWhenSelectionMoved: Boolean = false,
) {
    action()
    val current = selectionIsCurrent()
    if (current) refresh()
    if (current || markStaleWhenSelectionMoved) markStale()
}
