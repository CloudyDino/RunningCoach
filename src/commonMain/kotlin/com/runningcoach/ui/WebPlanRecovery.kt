package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import com.runningcoach.app.PendingPlanWrite
import kotlinx.coroutines.flow.StateFlow

internal data class WebPlanRecoveryState(
    val athleteId: String? = null,
    val pending: List<PendingPlanWrite> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val result: CreateResult? = null,
)

internal interface WebPlanRecovery {
    val state: StateFlow<WebPlanRecoveryState>

    suspend fun refresh(
        athleteId: String,
        preserveFeedback: Boolean = false,
    )

    suspend fun check(
        id: String,
        athleteId: String,
        retry: Boolean = false,
    )

    suspend fun abandon(
        id: String,
        athleteId: String,
    )
}
