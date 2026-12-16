package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DesktopPlanDetailsRecovery
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.ui.components.LocalOpenDialogs
import com.runningcoach.ui.components.LocalTextFocus
import com.runningcoach.ui.components.OpenDialogs
import com.runningcoach.ui.components.TextFocus
import com.runningcoach.ui.theme.ShortcutSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop

/**
 * The root composable: a neutral launch screen while the stored connection is checked, then Connect or the app shell
 * opened on [initialTab]. The window passes every key to [shortcuts], which the shell handles (DESIGN "Keyboard
 * shortcuts"); without it the shell listens for keys itself.
 */
@Composable
fun App(
    services: AppServices,
    initialTab: AppTab = AppTab.DASHBOARD,
    shortcuts: ShortcutRouter? = null,
) {
    val scope = rememberCoroutineScope()
    val connect = remember { ConnectHolder(services, scope).also { it.restore() } }
    val platform = remember { desktopPlatform(services) }
    RunningCoachApp(platform, connect, initialTab) { session, display, tab, onTab ->
        Shell(session, connect, display, platform.chrome, tab, shortcuts, onTab)
    }
}

/**
 * The session's calendar on [scope] with [graph]'s calendar services; a move saved, a workout deleted or a sick, injured
 * or holiday entry changed there is told to the session's other screens through [AppEvents].
 */
internal fun calendarHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    graph: SessionGraph,
): CalendarHolder =
    CalendarHolder(
        AppCalendarSession(session),
        scope,
        GraphCalendarServices(graph),
        DesktopTimeOffSession(session, graph.availability),
        AlwaysReadyCalendarEditGate(),
        NoCalendarRecovery(),
        onDeleted = { graph.events.emit(AppEvent.CalendarEdited) },
        onSpansChanged = { graph.events.emit(AppEvent.SpansChanged) },
        onMoved = { graph.events.emit(AppEvent.CalendarEdited) },
    )

internal suspend fun followSuggestionWrites(
    suggestions: SuggestionsHolder,
    events: AppEvents,
) {
    suggestions.changes.drop(1).collect { events.emit(AppEvent.SuggestionWritten) }
}

/**
 * How the desktop's screens follow a change made on another (until the screens are shared, each platform's own): a plan
 * written, a move saved, a workout deleted or time off changed marks [suggestions]' analysis out of date (availability
 * SPEC AC 105); a plan applied is the one to analyse next, not the one it replaced (COR-1); a Realign card applied or
 * rejected is analysed again at once. Time off changed, on the calendar or in Settings, is what the plan builder plans
 * around, so it runs [reloadBuilder] (SPEC D11, COR-2); one changed in Settings also runs [reloadAway], the calendar's
 * away periods.
 */
internal fun AppEvents.followOnDesktop(
    suggestions: SuggestionsHolder,
    reloadBuilder: () -> Unit,
    reloadAway: () -> Unit,
): () -> Unit =
    subscribe { event ->
        when (event) {
            AppEvent.CalendarEdited, AppEvent.PlanWritten -> suggestions.markStale()
            // A suggestion write the holder ran creates and may apply a plan, which the builder reads again; the holder
            // analyses again itself after its own writes, so this only reloads the builder, never re-marks the analysis.
            AppEvent.SuggestionWritten -> reloadBuilder()
            AppEvent.SpansChanged -> {
                suggestions.markStale()
                reloadBuilder()
            }
            AppEvent.TimeOffChanged -> {
                reloadBuilder()
                reloadAway()
                suggestions.markStale()
            }
            is AppEvent.PlanApplied -> suggestions.followApplied(event.athleteId, event.folderId)
            AppEvent.RealignChanged -> suggestions.analyse()
        }
    }

/**
 * The connected app: sidebar (or rail) and the [tab] page, with the keyboard shortcuts ([router]) and their list. A new
 * session gets fresh holders on the session's own scope, which logging out or replacing the key cancels, and waits for,
 * before it closes the session's client.
 */
@Composable
private fun Shell(
    session: AthleteSession,
    connect: ConnectHolder,
    display: DisplayHolder,
    chrome: PlatformChrome,
    tab: AppTab,
    router: ShortcutRouter?,
    onTab: (AppTab) -> Unit,
) {
    val sessionScope = remember { connect.sessionScope(session) }
    // The desktop restores a write on failure rather than journalling it, so its services take no recoveries.
    val graph = remember { SessionGraph(session, WriteRecoveries(planDetails = DesktopPlanDetailsRecovery)) }
    val events = graph.events
    val suggestions =
        remember {
            SuggestionsHolder(
                DesktopSuggestionsSession(session, graph.analysis, graph.accept, graph.threshold, graph.planDetails, graph.revisions),
                sessionScope,
                DesktopAcceptPolicy,
                AlwaysReadyPlanHistoryGate,
            ).also { it.analyse() }
        }
    val realign =
        remember {
            RealignHolder(
                session,
                graph.analysis,
                graph.revisions,
                sessionScope,
                Dispatchers.Default,
                onChanged = { events.emit(AppEvent.RealignChanged) },
                onApplied = { athleteId, folderId -> events.emit(AppEvent.PlanApplied(athleteId, folderId)) },
                loadError = { loadErrorText(it, session) },
                log = session.services.logger,
            )
        }
    val dashboard = remember { DashboardHolder(session, sessionScope) }
    // A plan is written in the display unit (QA-6).
    val units = LocalUnits.current
    val generator =
        remember {
            GeneratorHolder(
                session,
                graph.planWriter,
                graph.planDetails,
                sessionScope,
                Dispatchers.Default,
                { events.emit(AppEvent.PlanWritten) },
                { athleteId, folderId -> events.emit(AppEvent.PlanApplied(athleteId, folderId)) },
            ).also {
                it.setUnits(units)
                it.load()
            }
        }
    LaunchedEffect(generator, units) { generator.setUnits(units) }
    val calendar = remember { calendarHolder(session, sessionScope, graph) }
    val timeOff =
        remember {
            TimeOffHolder(session, sessionScope, graph.availability) { events.emit(AppEvent.TimeOffChanged) }
        }
    // Changes made anywhere in the session, which read what the plan builder's Realign shows again.
    val changes = rememberChangeCount(events)
    DisposableEffect(events) {
        val stop = events.followOnDesktop(suggestions, { generator.load() }, { calendar.reloadAwayPeriods() })
        onDispose { stop() }
    }
    // While a write runs for the session, or a move's save or a deletion, nothing that would change what it applies to
    // may: athletes, Manage athletes, the account (move-B RR-2, COR-4).
    val lock =
        remember {
            LockState(
                listOf(
                    LockSource(calendar.state, { it.lockHint != null || it.retrying || it.loose?.saving == true }, { it.lockHint }),
                    LockSource(suggestions.state, { it.writing }),
                    LockSource(generator.writeLaunches, { it > 0 }),
                    LockSource(session.writes.inFlight, { it.isNotEmpty() }, { SAVING }),
                ),
            ).also(calendar::withLock)
        }
    // The Suggestions holder's analysis feeds the sidebar's count, the switcher's flags and the Dashboard's card, which keep
    // the last finished one while the next runs (SPEC AC 101, 102).
    val summary = remember { SuggestionsSummary(sessionScope, { graph.analysis.analyse(null, null) }, { it.message.orEmpty() }) }
    LaunchedEffect(suggestions) { followSuggestionsSummary(summary, suggestions) }
    // Every write the holder ran is told to the session's other screens, as the web's was.
    LaunchedEffect(suggestions) { followSuggestionWrites(suggestions, events) }
    val athletes by session.athletes.collectAsState()
    LaunchedEffect(athletes) { summary.keep(athletes) }
    val summaries = remember { athleteSummaries(session, sessionScope, summary.pendingWritable, session.services.logger) }
    val summaryState by summary.state.collectAsState()
    val selected by session.selectedAthleteId.collectAsState()
    // Only what can be accepted counts; advisory suggestions are for information (SPEC AC 102).
    val suggestionCount =
        summaryState.suggestions.context
            ?.takeIf { summaryState.athleteId == selected }
            ?.suggestions
            ?.let(::actionableCount) ?: 0
    val athleteName =
        connect.state
            .collectAsState()
            .value
            .nameOf(session.selectedAthleteId.collectAsState().value)
    val shortcuts = remember { ShortcutState() }
    val textFocus = remember { TextFocus() }
    val dialogs = remember { OpenDialogs() }
    val run: (Shortcut) -> Boolean = { shortcut ->
        when (shortcut) {
            is Shortcut.Go -> onTab(shortcut.tab)
            Shortcut.Refresh ->
                when (tab) {
                    AppTab.DASHBOARD -> dashboard.refresh()
                    AppTab.CALENDAR -> calendar.refresh()
                    AppTab.GENERATE -> generator.load()
                    AppTab.SUGGESTIONS -> suggestions.analyse()
                    AppTab.SETTINGS -> {
                        connect.refreshNames()
                        timeOff.load()
                    }
                }
            Shortcut.ToggleHelp -> shortcuts.helpOpen = !shortcuts.helpOpen
            Shortcut.Close -> if (shortcuts.helpOpen) shortcuts.helpOpen = false else calendar.escape()
            Shortcut.PreviousMonth -> calendar.stepMonth(-1)
            Shortcut.NextMonth -> calendar.stepMonth(1)
            Shortcut.Today -> calendar.showToday()
            Shortcut.NextRow, Shortcut.PreviousRow, Shortcut.ReviewRow, Shortcut.RejectRow -> shortcuts.screen?.invoke(shortcut)
        }
        true
    }
    val handle by rememberUpdatedState { press: KeyPress ->
        shortcutFor(press, tab, textFocus.focused, shortcuts.helpOpen, dialogs.open)?.let(run) ?: false
    }
    DisposableEffect(router) {
        router?.handler = { handle(it) }
        onDispose { router?.handler = null }
    }
    val keys =
        if (router == null) {
            Modifier.onPreviewKeyEvent { it.type == KeyEventType.KeyDown && handle(it.toPress()) }
        } else {
            Modifier
        }
    CompositionLocalProvider(LocalShortcuts provides shortcuts, LocalTextFocus provides textFocus, LocalOpenDialogs provides dialogs) {
        AppShell(session, connect, chrome, tab, onTab, lock, suggestionCount, summaries, keys) {
            Box(Modifier.fillMaxSize()) {
                when (tab) {
                    AppTab.DASHBOARD -> {
                        val stale =
                            suggestions.state
                                .collectAsState()
                                .value.stale
                        // The suggestions card's analysis runs again as soon as it is shown after its inputs changed elsewhere.
                        LaunchedEffect(stale) { suggestions.analyseIfStale() }
                        DashboardScreen(
                            dashboard,
                            summary,
                            selected,
                            connect.state
                                .collectAsState()
                                .value
                                .nameOf(selected),
                            { dashboard.refresh() },
                            onTab,
                        )
                    }
                    AppTab.CALENDAR -> CalendarScreen(calendar, athleteName, lock) { onTab(AppTab.SETTINGS) }
                    AppTab.GENERATE ->
                        PlanScreen(
                            generator,
                            AlwaysReadyPlanHistoryGate,
                            NoPlanRecovery,
                            realign,
                            session.selectedAthleteId,
                            connect.state.collectAsState().value::nameOf,
                            lock,
                            sessionScope,
                            { onTab(AppTab.CALENDAR) },
                            changes,
                        )
                    AppTab.SUGGESTIONS ->
                        SuggestionsScreen(
                            suggestions,
                            realign,
                            AlwaysReadyPlanHistoryGate,
                            NoSuggestionsRecovery,
                            lock,
                            athleteName = athleteName,
                            timeOff = timeOff,
                            onViewCalendar = { onTab(AppTab.CALENDAR) },
                            scope = sessionScope,
                        )
                    AppTab.SETTINGS -> SettingsPage(connect, session, display, chrome, lock) { TimeOffSection(timeOff) }
                }
                if (shortcuts.helpOpen) {
                    ShortcutList(
                        Modifier.align(Alignment.TopEnd).padding(top = ShortcutSize.listTop, end = pagePadding()),
                        onClose = { shortcuts.helpOpen = false },
                    )
                }
            }
        }
    }
}
