package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import com.runningcoach.app.PendingPlanWrite
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/** The plan writes this device left unfinished for an athlete, and the outcome of the last one checked or released. */
internal data class PlanRecoveryState(
    val athleteId: String? = null,
    val pending: List<PendingPlanWrite> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val result: CreateResult? = null,
)

/** This device's unfinished plan writes: checked again, sent again or released (SPEC AC 271-274). */
internal interface PlanRecovery {
    val state: StateFlow<PlanRecoveryState>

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

/** The plan recovery of a device whose plan writes leave nothing unfinished to recover (the desktop restores on failure). */
internal object NoPlanRecovery : PlanRecovery {
    override val state: StateFlow<PlanRecoveryState> = MutableStateFlow(PlanRecoveryState()).asStateFlow()

    override suspend fun refresh(
        athleteId: String,
        preserveFeedback: Boolean,
    ) = Unit

    override suspend fun check(
        id: String,
        athleteId: String,
        retry: Boolean,
    ) = Unit

    override suspend fun abandon(
        id: String,
        athleteId: String,
    ) = Unit
}

/**
 * Calls [reload] after each outcome [recovery] reports for an unfinished plan write it checked, sent again or released:
 * one that finished a create or an apply changes the applied plan's record and the folder names taken.
 */
internal suspend fun followPlanRecovery(
    recovery: Flow<PlanRecoveryState>,
    reload: () -> Unit,
) = recovery
    .map { it.result }
    .distinctUntilChanged()
    .drop(1)
    .filterNotNull()
    .collect { reload() }
