package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import kotlinx.coroutines.CoroutineScope

internal fun testCalendarHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    onDeleted: () -> Unit = {},
    onSpansChanged: () -> Unit = {},
    onMoved: () -> Unit = {},
): CalendarHolder {
    val graph = SessionGraph(session, WriteRecoveries())
    return CalendarHolder(
        AppCalendarSession(session),
        scope,
        GraphCalendarServices(graph),
        DesktopTimeOffSession(session, graph.availability),
        AlwaysReadyCalendarEditGate(),
        NoCalendarRecovery(),
        onDeleted,
        onSpansChanged,
        onMoved,
    )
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
