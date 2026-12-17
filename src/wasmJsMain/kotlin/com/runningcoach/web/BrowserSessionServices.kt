package com.runningcoach.web

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.BrowserPlanWriting
import com.runningcoach.app.SessionGraph
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.WebStorage
import com.runningcoach.ui.AppGeneratorSession
import com.runningcoach.ui.AppPlatform
import com.runningcoach.ui.BrowserAcceptPolicy
import com.runningcoach.ui.ConnectedSessionFactory
import com.runningcoach.ui.ConnectedSessionServices
import com.runningcoach.ui.SignInHolder
import com.runningcoach.ui.browserReadErrorText
import com.runningcoach.ui.readLoadErrorText
import kotlinx.coroutines.CancellationException

/** Browser storage, write recovery and policy services consumed by the shared connected shell. */
internal fun browserSessionFactory(signIn: SignInHolder<BrowserSession>): ConnectedSessionFactory =
    ConnectedSessionFactory { appSession, scope ->
        val session = appSession as BrowserSession
        val store = session.store
        val recoveries = BrowserWriteRecoveries(session.ownerId)
        val graph = SessionGraph(session, recoveries.forServices)
        val editSession = session
        val edits = BrowserCalendarEdits(graph.moves, graph.deletes, graph.looseEdits)
        val calendarRecovery = BrowserCalendarRecovery(session.ownerId, store, edits, editSession)
        val history = BrowserPlanHistory(editSession, store)
        val planWriting = BrowserPlanWriting(graph.planWriter, graph.revisions)
        val planRecovery = BrowserPlanRecovery(planWriting, store, session.ownerId)
        val readError = { error: IntervalsApiException ->
            val current = signIn.state.value
            browserReadErrorText(error, current.oauth, session.reads.athleteIds.drop(1), current::nameOf)
        }
        val generatorSetup = BrowserGeneratorSetup(editSession, store, history, readError)
        val acceptRecovery = BrowserAcceptRecoveryController(session.ownerId, store, graph.accept)
        val detailsRecovery = BrowserDetailsRecovery(graph.planDetails) { session.reads.selectedAthleteId.value }
        val timeOffError = { error: IntervalsApiException ->
            val signedIn = signIn.state.value
            readLoadErrorText(error, signedIn.oauth, session.reads.athleteIds.drop(1), signedIn::nameOf)
                .replace("Settings → Account", "Settings")
        }
        val timeOffSession =
            BrowserTimeOffSession(
                editSession,
                session.reads,
                store,
                recoveries.spanCreate,
                recoveries.spanChange,
                graph.availability,
                timeOffError,
            )
        val threshold =
            BrowserThreshold(
                graph.threshold,
                recoveries.threshold,
                { session.reads.athleteIds },
                { session.reads.selectedAthleteId.value },
            )
        val suggestionsRecovery =
            BrowserSuggestionsRecovery(
                acceptRecovery,
                threshold,
                detailsRecovery,
                planRecovery,
                { session.reads.selectedAthleteId.value },
            )
        val suggestionsSession =
            BrowserSuggestionsSession(
                editSession,
                graph.analysis,
                graph.accept,
                threshold,
                graph.planDetails,
                revisions = planWriting.revisions,
                recovery = suggestionsRecovery,
                readError = readError,
            )
        val database = browserDatabase(session.ownerId)
        val analysis = AnalysisService(BrowserSummaryAnalysis(editSession, BrowserRecordPresence(database, session.ownerId)))
        val preferences =
            BrowserViewPreferences(store, session.ownerId) { athleteId, folderId ->
                history.start(athleteId, folderId)
            }
        var spanRecoveryChanged: () -> Unit = {}
        ConnectedSessionServices(
            session = session,
            graph = graph,
            generatorSession = AppGeneratorSession(editSession, readError, ::println),
            suggestionsSession = suggestionsSession,
            acceptPolicy = BrowserAcceptPolicy,
            calendarGate = BrowserCalendarEditGate(editSession, store, history, scope),
            calendarRecovery = calendarRecovery,
            historyGate = generatorSetup,
            planRecovery = planRecovery,
            timeOffSession = timeOffSession,
            spanRecovery =
                BrowserSpanRecovery(timeOffSession) {
                    spanRecoveryChanged()
                },
            thresholdRecovery = threshold,
            acceptRecovery = acceptRecovery,
            detailsRecovery = detailsRecovery,
            suggestionsRecovery = suggestionsRecovery,
            preferences = preferences::load,
            dashboardError = { error ->
                println("Read failed: IntervalsApiException HTTP ${error.status ?: "network"}")
                val names = signIn.state.value
                browserReadErrorText(error, names.oauth, session.reads.athleteIds.drop(1), names::nameOf)
            },
            summary = { athleteId ->
                val epoch = session.reads.selectionEpoch
                if (session.reads.selectedAthleteId.value != athleteId) {
                    throw CancellationException("Another athlete is selected")
                }
                val context = analysis.analyse(null, null)
                if (session.reads.selectionEpoch != epoch) {
                    throw CancellationException("Another athlete was selected")
                }
                context
            },
            refreshPlanState = { athleteId ->
                planRecovery.refresh(athleteId)
                generatorSetup.refresh(athleteId)
            },
            bindSpanRecoveryChanged = { spanRecoveryChanged = it },
            log = ::println,
        )
    }

internal fun browserPlatform(signIn: SignInHolder<BrowserSession>): AppPlatform =
    AppPlatform(
        webChrome(signIn.deviceName),
        BrowserDisplayStore(BrowserDisplay(WebStorage("localStorage"))),
        ::println,
        browserSessionFactory(signIn),
    )
