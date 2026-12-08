package com.runningcoach.ui

import com.runningcoach.domain.MethodId
import kotlinx.coroutines.flow.StateFlow

internal data class WebGeneratorSetupState(
    val athleteId: String? = null,
    val busy: Boolean = false,
    val ready: Boolean = false,
    val needsHistory: Boolean = false,
    val needsMethod: Boolean = false,
    val folderId: Long? = null,
    val error: String? = null,
    val pendingWrite: Boolean = false,
)

internal interface WebGeneratorSetup {
    val state: StateFlow<WebGeneratorSetupState>

    suspend fun refresh(athleteId: String)

    suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    )
}
