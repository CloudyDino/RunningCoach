package com.runningcoach.ui

import kotlinx.coroutines.flow.StateFlow

internal data class PendingAccept(
    val id: String,
    val athleteId: String,
    val workout: String,
)

internal data class AcceptPendingRecoveryState(
    val pending: List<PendingAccept> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)

internal interface AcceptPendingRecovery {
    val state: StateFlow<AcceptPendingRecoveryState>

    suspend fun refresh()

    suspend fun confirmChecked(id: String)
}
