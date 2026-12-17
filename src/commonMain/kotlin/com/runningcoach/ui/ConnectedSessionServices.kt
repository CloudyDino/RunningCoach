package com.runningcoach.ui

import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AppSession
import com.runningcoach.app.SessionGraph
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Platform services needed by the one connected shell. The shell owns shared holders and event wiring; a platform
 * supplies only storage, recovery and policy implementations here.
 */
internal data class ConnectedSessionServices(
    val session: AppSession,
    val graph: SessionGraph,
    val generatorSession: GeneratorSession,
    val suggestionsSession: SuggestionsSession,
    val acceptPolicy: AcceptPolicy,
    val calendarGate: CalendarEditGate,
    val calendarRecovery: CalendarRecovery,
    val historyGate: PlanHistoryGate,
    val planRecovery: PlanRecovery,
    val timeOffSession: TimeOffSession,
    val spanRecovery: PendingWrites,
    val thresholdRecovery: ThresholdWriteRecovery,
    val acceptRecovery: AcceptPendingRecovery,
    val detailsRecovery: PendingWrites,
    val suggestionsRecovery: SuggestionsRecovery,
    val preferences: suspend (athleteId: String, folderId: Long?) -> AppPreferences?,
    val dashboardError: (IntervalsApiException) -> String,
    val summary: suspend (String) -> AnalysisContext,
    val log: (String) -> Unit,
    val keyboardShortcuts: Boolean = false,
    val refreshPlanState: suspend (String) -> Unit = {},
    val bindSpanRecoveryChanged: (() -> Unit) -> Unit = {},
)

internal data object NoPendingWrites : PendingWrites {
    override val state: StateFlow<PendingWritesState> = MutableStateFlow(PendingWritesState()).asStateFlow()

    override suspend fun refresh() = Unit

    override suspend fun check(write: PendingWrite) = Unit

    override suspend fun release(write: PendingWrite) = Unit
}

internal data object NoAcceptPendingRecovery : AcceptPendingRecovery {
    override val state: StateFlow<AcceptPendingRecoveryState> = MutableStateFlow(AcceptPendingRecoveryState()).asStateFlow()

    override suspend fun refresh() = Unit

    override suspend fun confirmChecked(id: String) = Unit
}

internal data object NoThresholdWriteRecovery : ThresholdWriteRecovery {
    override val state: StateFlow<PendingWritesState> = MutableStateFlow(PendingWritesState()).asStateFlow()

    override suspend fun write(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ) = error("No threshold write recovery is wired for this session")

    override suspend fun refresh() = Unit

    override suspend fun check(write: PendingWrite) = Unit

    override suspend fun release(write: PendingWrite) = Unit
}

/** A platform session factory, called once for each connected session by [RunningCoachApp]. */
internal fun interface ConnectedSessionFactory {
    fun create(
        session: AppSession,
        scope: CoroutineScope,
    ): ConnectedSessionServices
}
