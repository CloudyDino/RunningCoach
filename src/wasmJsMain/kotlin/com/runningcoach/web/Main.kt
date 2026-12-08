package com.runningcoach.web

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.BrowserPlanDetailsRecovery
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.browserAcceptService
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.WebStorage
import com.runningcoach.ui.AppTab
import com.runningcoach.ui.AthleteSummaries
import com.runningcoach.ui.Brand
import com.runningcoach.ui.CalendarSpans
import com.runningcoach.ui.ConnectScreen
import com.runningcoach.ui.LocalScreenInsets
import com.runningcoach.ui.LocalWindowSize
import com.runningcoach.ui.ReadOnlyShell
import com.runningcoach.ui.RealignHolder
import com.runningcoach.ui.ScreenInsets
import com.runningcoach.ui.SharedGeneratorHolder
import com.runningcoach.ui.SignInHolder
import com.runningcoach.ui.SignInState
import com.runningcoach.ui.TimeOffHolder
import com.runningcoach.ui.Units
import com.runningcoach.ui.WebSuggestionsHolder
import com.runningcoach.ui.WebSuggestionsSummary
import com.runningcoach.ui.WebTimeOff
import com.runningcoach.ui.browserReadErrorText
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Muted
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
                BrowserReadSession(client, ownerId, athleteIds)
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
private fun BrowserApp(signIn: SignInHolder<BrowserReadSession>) {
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
        val store = remember(session) { BrowserPreferencesStore("runningcoach.preferences.${session.ownerId}") }
        val editSession = remember(session, store) { BrowserCalendarSession(session.client, session.reads, store, writes = session.writes) }
        val edits =
            remember(session, store) {
                val journal = BrowserWriteJournal("runningcoach.preferences.${session.ownerId}", session.ownerId)
                BrowserCalendarEdits(editSession, journal)
            }
        val recovery = remember(session, store) { BrowserCalendarRecovery(session.ownerId, store, edits, editSession) }
        val history = remember(session, store) { BrowserPlanHistory(editSession, store) }
        val planWriting =
            remember(session, store) {
                com.runningcoach.app.browserPlanWriting(editSession, "runningcoach.preferences.${session.ownerId}")
            }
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
        val accepting =
            remember(session, store) {
                val journal = BrowserWriteJournal("runningcoach.preferences.${session.ownerId}", session.ownerId)
                browserAcceptService(BrowserAcceptSession(editSession), journal)
            }
        val acceptRecovery =
            remember(session, store) { BrowserAcceptRecoveryController(session.ownerId, store, accepting) }
        val detailsWriter =
            remember(session, store) {
                PlanDetailsWriter(
                    editSession,
                    BrowserPlanDetailsRecovery(BrowserWriteJournal("runningcoach.preferences.${session.ownerId}", session.ownerId)),
                )
            }
        val detailsRecovery = remember(session, store) { BrowserDetailsRecovery(detailsWriter) { session.reads.selectedAthleteId.value } }
        val timeOff =
            remember(session, store) {
                val database = "runningcoach.preferences.${session.ownerId}"
                val journal = BrowserWriteJournal(database, session.ownerId)
                val record = BrowserRecordPresence(database, session.ownerId)
                val errorText = { e: IntervalsApiException ->
                    val signedIn = signIn.state.value
                    readLoadErrorText(e, signedIn.oauth, session.reads.athleteIds.drop(1), signedIn::nameOf)
                        .replace("Settings → Account", "Settings")
                }
                val timeOffSession = BrowserTimeOffSession(editSession, session.reads, store, journal, record, errorText)
                val changes = MutableStateFlow(0)
                val changed = { changes.update { it + 1 } }
                val holder = TimeOffHolder(timeOffSession, scope) { changed() }
                WebTimeOff(
                    holder,
                    CalendarSpans(timeOffSession, scope) {
                        changed()
                        holder.load()
                    },
                    BrowserSpanRecovery(timeOffSession) {
                        changed()
                        holder.load()
                    },
                    BrowserThreshold(editSession, { session.reads.athleteIds }, { session.reads.selectedAthleteId.value }, journal, record),
                    changes,
                )
            }
        val suggestionsSession =
            remember(session, store) {
                BrowserSuggestionsSession(
                    editSession,
                    AnalysisService(editSession),
                    accepting,
                    timeOff.threshold,
                    detailsWriter,
                    planWriting.revisions,
                    generatorLoadError,
                )
            }
        val summary =
            remember(session, store) {
                val database = "runningcoach.preferences.${session.ownerId}"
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
                    AnalysisService(editSession),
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
                    onWritten = { scope.launch { planRecovery.refresh(session.reads.selectedAthleteId.value) } },
                ).also { it.setUnits(savedUnits.first ?: Units.MILES) }
            }
        val actions =
            remember(session, store) {
                BrowserCalendarActions(editSession, store, edits, history, scope)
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
            )
        }
        return
    }
    val uri = LocalUriHandler.current
    val insets = LocalScreenInsets.current
    RunningCoachTheme(savedTheme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // Sign-in sizes its controls for touch in a phone's window too.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalWindowSize provides DpSize(maxWidth, maxHeight)) { SignInPage(state, signIn, insets, uri) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignInPage(
    state: SignInState<BrowserReadSession>,
    signIn: SignInHolder<BrowserReadSession>,
    insets: ScreenInsets,
    uri: UriHandler,
) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(start = insets.start, top = insets.top, end = insets.end, bottom = maxOf(insets.bottom, insets.keyboard)),
    ) {
        Box(Modifier.weight(1f)) {
            if (state.starting) {
                Text("Connecting…", Modifier.padding(Spacing.xxl))
            } else {
                ConnectScreen(
                    signIn,
                    brand = { Brand() },
                    keyHelp = "Your key is kept in this tab unless you choose to remember it.",
                    connectingHelp = "Complete sign-in on intervals.icu.",
                )
            }
        }
        Muted(
            "For everyday use, the desktop app is recommended.",
            Modifier.padding(horizontal = Spacing.l),
        )
        FlowRow(
            Modifier.fillMaxWidth().padding(Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            AppButton(
                "Download desktop app",
                { uri.openUri("https://github.com/CloudyDino/RunningCoach/releases") },
                kind = ButtonKind.GHOST,
            )
            AppButton("Privacy", { uri.openUri("privacy.html") }, kind = ButtonKind.GHOST)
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
