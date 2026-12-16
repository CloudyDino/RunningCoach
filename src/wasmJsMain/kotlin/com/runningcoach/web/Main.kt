package com.runningcoach.web

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.window.ComposeViewport
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppEvent
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.BrowserPlanWriting
import com.runningcoach.app.SessionGraph
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.WebStorage
import com.runningcoach.ui.AppCalendarSession
import com.runningcoach.ui.AppGeneratorSession
import com.runningcoach.ui.AppPlatform
import com.runningcoach.ui.AthleteSummaries
import com.runningcoach.ui.BrowserAcceptPolicy
import com.runningcoach.ui.CalendarHolder
import com.runningcoach.ui.DESKTOP_DOWNLOAD
import com.runningcoach.ui.DESKTOP_RECOMMENDED
import com.runningcoach.ui.DashboardHolder
import com.runningcoach.ui.GraphCalendarServices
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.LockSource
import com.runningcoach.ui.LockState
import com.runningcoach.ui.PRIVACY_PAGE
import com.runningcoach.ui.PlatformChrome
import com.runningcoach.ui.ReadOnlyShell
import com.runningcoach.ui.RealignHolder
import com.runningcoach.ui.RunningCoachApp
import com.runningcoach.ui.SAVING
import com.runningcoach.ui.SharedGeneratorHolder
import com.runningcoach.ui.SignInHolder
import com.runningcoach.ui.SuggestionsHolder
import com.runningcoach.ui.SuggestionsRecovery
import com.runningcoach.ui.SuggestionsSummary
import com.runningcoach.ui.TimeOffHolder
import com.runningcoach.ui.WEB_REMOVE_DETAIL
import com.runningcoach.ui.WebTimeOff
import com.runningcoach.ui.browserReadErrorText
import com.runningcoach.ui.followPlanRecovery
import com.runningcoach.ui.readLoadErrorText
import com.runningcoach.ui.suggestionsRecoveryLock
import com.runningcoach.ui.theme.preloadBundledFonts
import com.runningcoach.ui.theme.preloadSymbolFallbacks
import com.runningcoach.ui.weekProgress
import io.ktor.client.engine.js.Js
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.datetime.plus

internal fun browserLockState(
    otherSources: List<LockSource<*>>,
    suggestionsRecovery: SuggestionsRecovery,
): LockState = LockState(otherSources + suggestionsRecoveryLock(suggestionsRecovery.busy))

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    startupRefusal()?.let {
        showRefusal(it)
        return
    }
    initializeTimeZones()
    val scope = MainScope()
    val signIn =
        startBrowserSignIn(
            engineFactory = { Js.create() },
            scope = scope,
            logger = {},
            openSession = { client, ownerId, athleteIds, _ ->
                requestPersistentStorage()
                openBrowserSession(client, ownerId, athleteIds)
            },
        )
    scope.launch {
        try {
            preloadBundledFonts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showStartupError()
            return@launch
        }
        ComposeViewport("app", configure = { fontFallbackUrl = null }) {
            val resolver = LocalFontFamilyResolver.current
            var fontsReady by remember { mutableStateOf(false) }
            LaunchedEffect(resolver) {
                try {
                    preloadSymbolFallbacks(resolver)
                    fontsReady = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showStartupError()
                }
            }
            if (fontsReady) {
                val insets by BrowserInsets.state
                CompositionLocalProvider(LocalUriHandler provides SafeBrowserUriHandler, LocalScreenInsets provides insets) {
                    BrowserApp(signIn)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrowserApp(signIn: SignInHolder<BrowserSession>) {
    val platform =
        remember { AppPlatform(webChrome(signIn.deviceName), BrowserDisplayStore(BrowserDisplay(WebStorage("localStorage"))), ::println) }
    RunningCoachApp(platform, signIn) { session, display, tab, onTab ->
        val scope = remember(session) { signIn.sessionScope(session) }
        val store = session.store
        val editSession = session
        // Every write service of the session, each with this browser's durable recovery.
        val recoveries = remember(session) { BrowserWriteRecoveries(session.ownerId) }
        val graph = remember(session) { SessionGraph(session, recoveries.forServices) }
        val events = graph.events
        val edits = remember(session) { BrowserCalendarEdits(graph.moves, graph.deletes, graph.looseEdits) }
        val recovery = remember(session, store) { BrowserCalendarRecovery(session.ownerId, store, edits, editSession) }
        val history = remember(session, store) { BrowserPlanHistory(editSession, store) }
        val planWriting = remember(session) { BrowserPlanWriting(graph.planWriter, graph.revisions) }
        val planRecovery = remember(session, store) { BrowserPlanRecovery(planWriting, store, session.ownerId) }
        val generatorLoadError =
            remember(session, signIn) {
                { error: IntervalsApiException ->
                    val current = signIn.state.value
                    browserReadErrorText(error, current.oauth, session.reads.athleteIds.drop(1), current::nameOf)
                }
            }
        val generatorSetup = remember(session, store) { BrowserGeneratorSetup(editSession, store, history, generatorLoadError) }
        val refreshPlanState: (String) -> Unit = { athleteId ->
            scope.launch {
                planRecovery.refresh(athleteId)
                generatorSetup.refresh(athleteId)
            }
        }
        val accepting = graph.accept
        val acceptRecovery =
            remember(session, store) { BrowserAcceptRecoveryController(session.ownerId, store, accepting) }
        val detailsWriter = graph.planDetails
        val detailsRecovery = remember(session, store) { BrowserDetailsRecovery(detailsWriter) { session.reads.selectedAthleteId.value } }
        val timeOffSession =
            remember(session, store) {
                val errorText = { e: IntervalsApiException ->
                    val signedIn = signIn.state.value
                    readLoadErrorText(e, signedIn.oauth, session.reads.athleteIds.drop(1), signedIn::nameOf)
                        .replace("Settings → Account", "Settings")
                }
                BrowserTimeOffSession(
                    editSession,
                    session.reads,
                    store,
                    recoveries.spanCreate,
                    recoveries.spanChange,
                    graph.availability,
                    errorText,
                )
            }
        val timeOff =
            remember(session, store) {
                val holder = TimeOffHolder(timeOffSession, scope, ::println) { events.emit(AppEvent.TimeOffChanged) }
                WebTimeOff(
                    holder,
                    BrowserSpanRecovery(timeOffSession) {
                        events.emit(AppEvent.TimeOffChanged)
                        holder.load()
                    },
                    BrowserThreshold(
                        graph.threshold,
                        recoveries.threshold,
                        { session.reads.athleteIds },
                        { session.reads.selectedAthleteId.value },
                    ),
                )
            }
        val suggestionsRecovery =
            remember(session, store) {
                BrowserSuggestionsRecovery(
                    acceptRecovery,
                    timeOff.threshold,
                    detailsRecovery,
                    planRecovery,
                    { session.reads.selectedAthleteId.value },
                )
            }
        val suggestionsSession =
            remember(session, store) {
                BrowserSuggestionsSession(
                    editSession,
                    graph.analysis,
                    accepting,
                    timeOff.threshold,
                    detailsWriter,
                    revisions = planWriting.revisions,
                    recovery = suggestionsRecovery,
                    readError = generatorLoadError,
                )
            }
        val summary =
            remember(session, store) {
                val database = browserDatabase(session.ownerId)
                val analysis = AnalysisService(BrowserSummaryAnalysis(editSession, BrowserRecordPresence(database, session.ownerId)))
                SuggestionsSummary(
                    scope,
                    { athlete ->
                        val epoch = session.reads.selectionEpoch
                        if (session.reads.selectedAthleteId.value != athlete) throw CancellationException("Another athlete is selected")
                        val context = analysis.analyse(null, null)
                        if (session.reads.selectionEpoch != epoch) throw CancellationException("Another athlete was selected")
                        context
                    },
                    suggestionsSession::errorText,
                )
            }
        val athleteSummaries =
            remember(session, store) {
                val reads = session.reads
                AthleteSummaries(scope, { reads.athleteIds }, reads.athletes, summary.pendingWritable, reads::weekProgress, ::println)
            }
        val suggestions =
            remember(session, store) {
                SuggestionsHolder(
                    suggestionsSession,
                    scope,
                    BrowserAcceptPolicy,
                    generatorSetup,
                )
            }
        val generator =
            remember(session, store) {
                val generatorSession =
                    AppGeneratorSession(editSession, generatorLoadError, ::println)
                SharedGeneratorHolder(
                    generatorSession,
                    planWriting.writer,
                    scope,
                    Dispatchers.Default,
                    onWritten = {
                        events.emit(AppEvent.PlanWritten)
                        scope.launch { planRecovery.refresh(session.reads.selectedAthleteId.value) }
                    },
                    // Only a write that may have applied a plan changes which one Suggestions follows (RR-1).
                    onApplied = { athleteId, folderId -> events.emit(AppEvent.PlanApplied(athleteId, folderId)) },
                    planDetailsWriter = detailsWriter,
                    log = ::println,
                    // Loaded once the selected athlete's browser history is ready, never before (C-G3).
                    historyReadyFor = generatorSetup.state.map { it.athleteId.takeIf { _ -> it.ready } },
                ).also { it.setUnits(display.state.value.units) }
            }
        val realign =
            remember(session, store) {
                RealignHolder(
                    editSession,
                    graph.analysis,
                    planWriting.revisions,
                    scope,
                    Dispatchers.Default,
                    // As on the desktop: told to the session's screens, which analyse again and follow what was applied.
                    onChanged = {
                        refreshPlanState(session.reads.selectedAthleteId.value)
                        events.emit(AppEvent.RealignChanged)
                    },
                    onApplied = { athleteId, folderId ->
                        refreshPlanState(athleteId)
                        events.emit(AppEvent.PlanApplied(athleteId, folderId))
                        // The plan builder reads the applied plan's record again; its own writes keep theirs.
                        generator.reload()
                    },
                    loadError = generatorLoadError,
                    log = ::println,
                )
            }
        // A plan write finished or released here changes what the plan builder read.
        LaunchedEffect(planRecovery, generator) { followPlanRecovery(planRecovery.state) { generator.reload() } }
        // Suggestion writes are told to the session's other screens; the calendar holder tells its own through its callbacks.
        LaunchedEffect(suggestions) { suggestions.changes.drop(1).collect { events.emit(AppEvent.SuggestionWritten) } }
        val actions =
            remember(session, store) {
                CalendarHolder(
                    AppCalendarSession(editSession),
                    scope,
                    GraphCalendarServices(graph),
                    timeOffSession,
                    WebCalendarEditGate(editSession, store, history, scope),
                    recovery,
                    onDeleted = { events.emit(AppEvent.CalendarEdited) },
                    onSpansChanged = { events.emit(AppEvent.SpansChanged) },
                    onMoved = { events.emit(AppEvent.CalendarEdited) },
                )
            }
        // While a write, a recovery check or a setup step runs, nothing that would change what it applies to may start.
        val lock =
            remember(session, store) {
                browserLockState(
                    listOf(
                        LockSource(actions.state, { it.lockHint != null || it.retrying || it.loose?.saving == true }, { it.lockHint }),
                        LockSource(actions.gate.status, { it.loading }),
                        LockSource(actions.recovery.state, { it.busy }),
                        LockSource(planRecovery.state, { it.busy }),
                        LockSource(acceptRecovery.state, { it.busy }),
                        LockSource(detailsRecovery.state, { it.busy }),
                        LockSource(suggestions.state, { it.writing }),
                        LockSource(generatorSetup.state, { it.busy }),
                        LockSource(generator.writeLaunches, { it > 0 }),
                        LockSource(session.writes.inFlight, { it.isNotEmpty() }, { SAVING }),
                    ),
                    suggestionsRecovery,
                ).also(actions::withLock)
            }
        val preferences: suspend (String, Long?) -> AppPreferences? =
            remember(session, store) {
                val loader = BrowserViewPreferences(store, session.ownerId) { athleteId, folderId -> history.start(athleteId, folderId) }
                loader::load
            }
        // Loaded again by the shell after every change made here, as the desktop's after every write it finishes.
        val dashboard =
            remember(session, store) {
                DashboardHolder(
                    session,
                    scope,
                    { athleteId, folderId -> preferences(athleteId, folderId) },
                    emptyFlow(),
                    { e ->
                        println("Read failed: IntervalsApiException HTTP ${e.status ?: "network"}")
                        val names = signIn.state.value
                        browserReadErrorText(e, names.oauth, session.reads.athleteIds.drop(1), names::nameOf)
                    },
                    ::println,
                )
            }
        ReadOnlyShell(
            session,
            scope,
            signIn,
            display,
            platform.chrome,
            actions,
            planRecovery,
            generator,
            generatorSetup,
            timeOff,
            acceptRecovery,
            suggestions,
            suggestionsRecovery,
            detailsRecovery,
            realign,
            tab,
            onTab,
            summary,
            athleteSummaries,
            dashboard,
            events = events,
            lock = lock,
        )
    }
}

/** How the browser says itself in the shared app: credentials kept in [deviceName] unless remembered, data there too. */
private fun webChrome(deviceName: String) =
    PlatformChrome(
        keyHelp = "Your key is kept in this tab unless you choose to remember it.",
        connectingHelp = "Complete sign-in on intervals.icu.",
        aboutLocation = deviceName,
        removeDetail = WEB_REMOVE_DETAIL,
        note = DESKTOP_RECOMMENDED,
        downloadUrl = DESKTOP_DOWNLOAD,
        privacyUrl = PRIVACY_PAGE,
    )

private fun showStartupError(): Unit =
    js("document.getElementById('app').textContent = 'Could not load the app fonts. Check your connection and reload.'")

private fun requestPersistentStorage(): Unit =
    js(
        """
        {
            if (navigator.storage && navigator.storage.persist) {
                navigator.storage.persist().then(
                    granted => { if (!granted) console.info("Persistent browser storage was not granted."); },
                    () => console.info("Could not request persistent browser storage.")
                );
            } else {
                console.info("Persistent browser storage is unavailable.");
            }
        }
        """,
    )

private object SafeBrowserUriHandler : UriHandler {
    override fun openUri(uri: String) = openSafely(uri)
}

private fun openSafely(uri: String): Unit = js("{ window.open(uri, '_blank', 'noopener,noreferrer'); }")
