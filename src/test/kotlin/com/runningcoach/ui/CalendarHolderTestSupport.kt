package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.domain.MethodId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal fun testCalendarHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onDeleted: () -> Unit = {},
    onSpansChanged: () -> Unit = {},
    onMoved: () -> Unit = {},
    gate: CalendarEditGate = AlwaysReadyCalendarEditGate(),
): CalendarHolder {
    val graph = SessionGraph(session, WriteRecoveries())
    return CalendarHolder(
        AppCalendarSession(session),
        scope,
        GraphCalendarServices(graph),
        DesktopTimeOffSession(session, graph.availability),
        gate,
        NoCalendarRecovery(),
        onDeleted,
        onSpansChanged,
        onMoved,
    )
}

/** A gate whose answer the test drives, standing in for the browser's history and method checks. */
internal class MutableCalendarEditGate : CalendarEditGate {
    private val mutable = MutableStateFlow(CalendarEditGateStatus())
    override val status: StateFlow<CalendarEditGateStatus> = mutable

    override val partialHistory = true

    override suspend fun prepare(
        entry: DayEntry,
        calendar: CalendarState,
    ): CalendarEditPreparation = CalendarEditPreparation.Ready

    override fun startHistory(): Job? = null

    override fun chooseMethod(method: MethodId) = Unit

    override fun reset() {
        mutable.value = CalendarEditGateStatus()
    }

    /** Answers what [status] then shows. */
    fun setStatus(status: CalendarEditGateStatus) {
        mutable.value = status
    }
}

internal fun testDesktopTimeOffSession(session: AthleteSession): DesktopTimeOffSession {
    val graph = SessionGraph(session, WriteRecoveries())
    return DesktopTimeOffSession(session, graph.availability)
}

internal fun testTimeOffHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onChanged: () -> Unit = {},
): TimeOffHolder = TimeOffHolder(testDesktopTimeOffSession(session), scope, session.services.logger, onChanged)

internal fun testAwayPeriodsHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onChanged: () -> Unit = {},
): AwayPeriodsHolder = AwayPeriodsHolder(testDesktopTimeOffSession(session), scope, session.services.logger, onChanged)
