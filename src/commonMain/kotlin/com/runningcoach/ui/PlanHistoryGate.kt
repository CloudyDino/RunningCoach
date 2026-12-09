package com.runningcoach.ui

import com.runningcoach.domain.MethodId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether [athleteId]'s plan history on this device lets the plan builder run: [ready], or it first needs this device to
 * start keeping it ([needsHistory]), with a training method when the plan's own details don't name one ([needsMethod]).
 * A gate for every athlete at once has no [athleteId].
 */
internal data class PlanHistoryGateState(
    val athleteId: String? = null,
    val busy: Boolean = false,
    val ready: Boolean = false,
    val needsHistory: Boolean = false,
    val needsMethod: Boolean = false,
    val folderId: Long? = null,
    val error: String? = null,
    val pendingWrite: Boolean = false,
) {
    /** Whether the plan builder may load and write for [athleteId] now. */
    fun readyFor(athleteId: String): Boolean = ready && !busy && (this.athleteId == null || this.athleteId == athleteId)
}

/**
 * What stands between the plan builder and an athlete's plan history (SPEC "Storage"): a device that keeps only part of
 * it ([partialHistory], the browser) checks it for each athlete and starts keeping it when asked; one that keeps all of
 * it (the desktop) is always ready.
 */
internal interface PlanHistoryGate {
    val state: StateFlow<PlanHistoryGateState>

    /** Whether this device's history may be missing or partial, so the plan builder says what it can't know. */
    val partialHistory: Boolean

    suspend fun refresh(athleteId: String)

    suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    )
}

/** The gate of a device that keeps every athlete's whole plan history: always ready, with nothing to check or start. */
internal object AlwaysReadyPlanHistoryGate : PlanHistoryGate {
    override val state: StateFlow<PlanHistoryGateState> = MutableStateFlow(PlanHistoryGateState(ready = true)).asStateFlow()
    override val partialHistory = false

    override suspend fun refresh(athleteId: String) = Unit

    override suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    ) = Unit
}
