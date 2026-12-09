package com.runningcoach.web

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.ComposeViewport
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppEvent
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.BrowserPlanWriting
import com.runningcoach.app.SessionGraph
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.WebStorage
import com.runningcoach.ui.AppTab
import com.runningcoach.ui.AthleteSummaries
import com.runningcoach.ui.Brand
import com.runningcoach.ui.CalendarSpans
import com.runningcoach.ui.ConnectScreen
import com.runningcoach.ui.DESKTOP_DOWNLOAD
import com.runningcoach.ui.DOWNLOAD_LABEL
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.LocalWindowSize
import com.runningcoach.ui.LockSource
import com.runningcoach.ui.LockState
import com.runningcoach.ui.PRIVACY_LABEL
import com.runningcoach.ui.PRIVACY_PAGE
import com.runningcoach.ui.ReadOnlyShell
import com.runningcoach.ui.RealignHolder
import com.runningcoach.ui.SharedGeneratorHolder
import com.runningcoach.ui.SignInFrame
import com.runningcoach.ui.SignInHolder
import com.runningcoach.ui.SignInLink
import com.runningcoach.ui.SignInState
import com.runningcoach.ui.TimeOffHolder
import com.runningcoach.ui.Units
import com.runningcoach.ui.WebSuggestionsHolder
import com.runningcoach.ui.WebSuggestionsSummary
import com.runningcoach.ui.WebTimeOff
import com.runningcoach.ui.browserReadErrorText
import com.runningcoach.ui.readLoadErrorText
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.preloadBundledFonts
import com.runningcoach.ui.theme.preloadSymbolFallbacks
import com.runningcoach.ui.weekProgress
import io.ktor.client.engine.js.Js
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.datetime.plus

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
    val state by signIn.state.collectAsState()
    val session = state.session
    val display = remember { BrowserDisplay(WebStorage("localStorage")) }
    // Read again as the session changes, so removing local data at sign-out shows the defaults.
    val savedTheme = remember(session) { display.theme() }
    if (session != null) {
        var tab by remember { mutableStateOf(AppTab.DASHBOARD) }
        val scope = remember(session) { signIn.sessionScope(session) }
        // As the desktop app does: each athlete's name is read again, so a record saved without one shows the name, not the id.
        LaunchedEffect(session) { signIn.refreshNames() }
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
        val timeOff =
            remember(session, store) {
                val errorText = { e: IntervalsApiException ->
                    val signedIn = signIn.state.value
                    readLoadErrorText(e, signedIn.oauth, session.reads.athleteIds.drop(1), signedIn::nameOf)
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
                        errorText,
                    )
                val holder = TimeOffHolder(timeOffSession, scope) { events.emit(AppEvent.TimeOffChanged) }
                WebTimeOff(
                    holder,
                    CalendarSpans(timeOffSession, scope) {
                        events.emit(AppEvent.SpansChanged)
                        holder.load()
                    },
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
        val suggestionsSession =
            remember(session, store) {
                BrowserSuggestionsSession(
                    editSession,
                    graph.analysis,
                    accepting,
                    timeOff.threshold,
                    detailsWriter,
                    planWriting.revisions,
                    generatorLoadError,
                )
            }
        val summary =
            remember(session, store) {
                val database = browserDatabase(session.ownerId)
                val analysis = AnalysisService(BrowserSummaryAnalysis(editSession, BrowserRecordPresence(database, session.ownerId)))
                WebSuggestionsSummary(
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
                WebSuggestionsHolder(
                    suggestionsSession,
                    scope,
                ) {
                    acceptRecovery.refresh()
                    timeOff.threshold.refresh()
                    detailsRecovery.refresh()
                    planRecovery.refresh(session.reads.selectedAthleteId.value)
                }
            }
        val realign =
            remember(session, store) {
                RealignHolder(
                    editSession,
                    graph.analysis,
                    planWriting.revisions,
                    scope,
                    Dispatchers.Default,
                    onChanged = {
                        suggestions.load()
                        refreshPlanState(session.reads.selectedAthleteId.value)
                    },
                    onApplied = { athleteId, _ -> refreshPlanState(athleteId) },
                    loadError = generatorLoadError,
                )
            }
        val savedUnits =
            remember(session) {
                try {
                    display.units() to null
                } catch (e: Exception) {
                    Units.MILES to "Could not read distance units from this browser."
                }
            }
        val generator =
            remember(session, store) {
                val generatorSession =
                    BrowserGeneratorSession(editSession, generatorLoadError, {})
                SharedGeneratorHolder(
                    generatorSession,
                    planWriting.writer,
                    scope,
                    Dispatchers.Default,
                    onWritten = {
                        events.emit(AppEvent.PlanWritten)
                        scope.launch { planRecovery.refresh(session.reads.selectedAthleteId.value) }
                    },
                    planDetailsWriter = detailsWriter,
                ).also { it.setUnits(savedUnits.first ?: Units.MILES) }
            }
        val actions =
            remember(session, store) {
                BrowserCalendarActions(editSession, store, edits, history, scope)
            }
        // Calendar edits and suggestion writes count their changes; each is told to the session's other screens.
        LaunchedEffect(actions) { actions.changes.drop(1).collect { events.emit(AppEvent.CalendarEdited) } }
        LaunchedEffect(suggestions) { suggestions.changes.drop(1).collect { events.emit(AppEvent.SuggestionWritten) } }
        // While a write, a recovery check or a setup step runs, nothing that would change what it applies to may start.
        val lock =
            remember(session, store) {
                LockState(
                    listOf(
                        LockSource(actions.state, { it.lockHint != null || it.retrying || it.loose?.saving == true }),
                        LockSource(actions.editStatus, { it.loading }),
                        LockSource(planRecovery.state, { it.busy }),
                        LockSource(acceptRecovery.state, { it.busy }),
                        LockSource(detailsRecovery.state, { it.busy }),
                        LockSource(suggestions.state, { it.writing }),
                        LockSource(generatorSetup.state, { it.busy }),
                        LockSource(generator.writeLaunches, { it > 0 }),
                    ),
                )
            }
        val preferences: suspend (String, Long?) -> AppPreferences? =
            remember(session, store) {
                val loader = BrowserViewPreferences(store, session.ownerId) { athleteId, folderId -> history.start(athleteId, folderId) }
                loader::load
            }
        // Keyed to the session, as on the desktop: a key replace starts every screen afresh on the new session (its
        // reads, the calendar's day gestures, the account row's "Key replaced"), while the page shown stays.
        key(session) {
            ReadOnlyShell(
                session.reads,
                preferences,
                scope,
                signIn,
                savedUnits.first,
                savedUnits.second,
                display::saveUnits,
                recovery,
                actions,
                planRecovery,
                generator,
                generatorSetup,
                timeOff,
                acceptRecovery,
                suggestions,
                detailsRecovery,
                realign,
                savedTheme,
                display::saveTheme,
                tab,
                { tab = it },
                summary,
                athleteSummaries,
                events = events,
                lock = lock,
            )
        }
        return
    }
    val uri = LocalUriHandler.current
    RunningCoachTheme(savedTheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // Sign-in sizes its controls for touch in a phone's window too.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalWindowSize provides DpSize(maxWidth, maxHeight)) { SignInPage(state, signIn, uri) }
            }
        }
    }
}

/** The browser's sign-in page: the shared [SignInFrame] with the desktop app's link and Privacy. */
@Composable
private fun SignInPage(
    state: SignInState<BrowserSession>,
    signIn: SignInHolder<BrowserSession>,
    uri: UriHandler,
) {
    SignInFrame(
        "For everyday use, the desktop app is recommended.",
        listOf(SignInLink(DOWNLOAD_LABEL) { uri.openUri(DESKTOP_DOWNLOAD) }, SignInLink(PRIVACY_LABEL) { uri.openUri(PRIVACY_PAGE) }),
    ) { footer ->
        if (state.starting) {
            Text("Connecting…", Modifier.padding(Spacing.xxl))
        } else {
            ConnectScreen(
                signIn,
                brand = { Brand() },
                keyHelp = "Your key is kept in this tab unless you choose to remember it.",
                connectingHelp = "Complete sign-in on intervals.icu.",
                footer = footer,
            )
        }
    }
}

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
