package com.runningcoach.ui

import kotlinx.coroutines.flow.StateFlow

internal data class CalendarPendingEdit(
    val id: String,
    val label: String,
    val deletion: Boolean,
    val athleteId: String,
    val loose: Boolean = false,
)

internal data class CalendarRecoveryState(
    val pending: List<CalendarPendingEdit> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)

internal interface CalendarRecovery {
    val state: StateFlow<CalendarRecoveryState>

    suspend fun refresh()

    suspend fun confirmChecked(edit: CalendarPendingEdit)
}
