package com.runningcoach.ui

import kotlinx.coroutines.flow.StateFlow

internal data class PendingWebAccept(
    val id: String,
    val athleteId: String,
    val workout: String,
)

internal data class WebAcceptRecoveryState(
    val pending: List<PendingWebAccept> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)

internal interface WebAcceptRecovery {
    val state: StateFlow<WebAcceptRecoveryState>

    suspend fun refresh()

    suspend fun confirmChecked(id: String)
}
