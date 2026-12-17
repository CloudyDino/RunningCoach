package com.runningcoach.ui

import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DesktopPlanDetailsRecovery
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.app.prefsIo
import com.runningcoach.data.AppPreferences

/** Desktop-only storage, recovery and policy implementations; shared holders are built by [ConnectedShell]. */
internal fun desktopSessionFactory(services: AppServices): ConnectedSessionFactory =
    ConnectedSessionFactory { appSession, _ ->
        val session = appSession as AthleteSession
        val graph = SessionGraph(session, WriteRecoveries(planDetails = DesktopPlanDetailsRecovery))
        val suggestions =
            DesktopSuggestionsSession(
                session,
                graph.analysis,
                graph.accept,
                graph.threshold,
                graph.planDetails,
                graph.revisions,
            )
        ConnectedSessionServices(
            session = session,
            graph = graph,
            generatorSession = AppGeneratorSession(session, { loadErrorText(it, session) }, services.logger),
            suggestionsSession = suggestions,
            acceptPolicy = DesktopAcceptPolicy,
            calendarGate = AlwaysReadyCalendarEditGate(),
            calendarRecovery = NoCalendarRecovery(),
            historyGate = AlwaysReadyPlanHistoryGate,
            planRecovery = NoPlanRecovery,
            timeOffSession = DesktopTimeOffSession(session, graph.availability),
            spanRecovery = NoPendingWrites,
            thresholdRecovery = NoThresholdWriteRecovery,
            acceptRecovery = NoAcceptPendingRecovery,
            detailsRecovery = NoPendingWrites,
            suggestionsRecovery = NoSuggestionsRecovery,
            preferences = { _, _ ->
                try {
                    services.prefsIo("read") { it.load() }
                } catch (e: PreferencesException) {
                    services.logger("Dashboard preferences unreadable: ${e.message}")
                    AppPreferences()
                }
            },
            dashboardError = { loadErrorText(it, session) },
            summary = { graph.analysis.analyse(null, null) },
            log = services.logger,
            keyboardShortcuts = true,
        )
    }
