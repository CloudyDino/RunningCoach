package com.runningcoach.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppSession
import com.runningcoach.app.CreateResult
import com.runningcoach.ui.components.LocalOpenDialogs
import com.runningcoach.ui.components.LocalTextFocus
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.OpenDialogs
import com.runningcoach.ui.components.TextFocus
import com.runningcoach.ui.theme.ShortcutSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant

/** The connected shell shared by every platform; sign-in owns credentials and the session lifecycle. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectedShell(
    session: AppSession,
    sessionScope: CoroutineScope,
    signIn: SignInHolder<*>,
    display: DisplayHolder,
    chrome: PlatformChrome,
    services: ConnectedSessionServices,
    initialTab: AppTab,
    onTab: (AppTab) -> Unit,
    router: ShortcutRouter? = null,
) {
    val units = LocalUnits.current
    val graph = services.graph
    val events = graph.events
    val planRecovery = services.planRecovery
    val generatorSetup = services.historyGate
    val acceptRecovery = services.acceptRecovery
    val detailsRecovery = services.detailsRecovery
    val suggestions =
        remember(services) {
            SuggestionsHolder(services.suggestionsSession, sessionScope, services.acceptPolicy, generatorSetup).also {
                if (!generatorSetup.partialHistory) it.analyse()
            }
        }
    val generator =
        remember(services) {
            SharedGeneratorHolder(
                services.generatorSession,
                graph.planWriter,
                sessionScope,
                Dispatchers.Default,
                onWritten = {
                    events.emit(AppEvent.PlanWritten)
                    sessionScope.launch { services.refreshPlanState(session.selectedAthleteId.value) }
                },
                onApplied = { athleteId, folderId ->
                    events.emit(AppEvent.PlanApplied(athleteId, folderId))
                    sessionScope.launch { services.refreshPlanState(athleteId) }
                },
                planDetailsWriter = graph.planDetails,
                log = services.log,
                historyReadyFor =
                    generatorSetup.state
                        .map { it.athleteId.takeIf { _ -> it.ready } }
                        .takeIf { generatorSetup.partialHistory },
            ).also {
                if (!generatorSetup.partialHistory) {
                    it.setUnits(units)
                    it.load()
                }
            }
        }
    val realign =
        remember(services) {
            RealignHolder(
                session,
                graph.analysis,
                graph.revisions,
                sessionScope,
                Dispatchers.Default,
                onChanged = {
                    events.emit(AppEvent.RealignChanged)
                    sessionScope.launch { services.refreshPlanState(session.selectedAthleteId.value) }
                },
                onApplied = { athleteId, folderId ->
                    events.emit(AppEvent.PlanApplied(athleteId, folderId))
                    sessionScope.launch { services.refreshPlanState(athleteId) }
                    generator.reload()
                },
                loadError = services.dashboardError,
                log = services.log,
            )
        }
    val timeOff =
        remember(services) {
            TimeOffComponents(
                TimeOffHolder(services.timeOffSession, sessionScope, services.log) {
                    events.emit(AppEvent.TimeOffChanged)
                },
                services.spanRecovery,
                services.thresholdRecovery,
            )
        }
    val calendar =
        remember(services) {
            CalendarHolder(
                AppCalendarSession(session),
                sessionScope,
                GraphCalendarServices(graph),
                services.timeOffSession,
                services.calendarGate,
                services.calendarRecovery,
                onDeleted = { events.emit(AppEvent.CalendarEdited) },
                onSpansChanged = { events.emit(AppEvent.SpansChanged) },
                onMoved = { events.emit(AppEvent.CalendarEdited) },
            )
        }
    LaunchedEffect(timeOff, calendar) {
        services.bindSpanRecoveryChanged {
            timeOff.holder.reread()
            calendar.reloadAwayPeriods()
        }
    }
    val dashboard =
        remember(services) {
            DashboardHolder(session, sessionScope, services.preferences, emptyFlow(), services.dashboardError, services.log)
        }
    val summary =
        remember(services) {
            SuggestionsSummary(sessionScope, services.summary, services.suggestionsSession::errorText)
        }
    val athleteSummaries =
        remember(services, summary) {
            athleteSummaries(session, sessionScope, summary.pendingWritable, services.log)
        }
    val lock =
        remember(services, calendar) {
            LockState(
                listOf(
                    LockSource(calendar.state, { it.lockHint != null || it.retrying || it.loose?.saving == true }, { it.lockHint }),
                    LockSource(calendar.gate.status, { it.loading }),
                    LockSource(calendar.recovery.state, { it.busy }),
                    LockSource(planRecovery.state, { it.busy }),
                    LockSource(acceptRecovery.state, { it.busy }),
                    LockSource(detailsRecovery.state, { it.busy }),
                    LockSource(suggestions.state, { it.writing }),
                    LockSource(generatorSetup.state, { it.busy }),
                    LockSource(generator.writeLaunches, { it > 0 }),
                    LockSource(session.writes.inFlight, { it.isNotEmpty() }, { SAVING }),
                    suggestionsRecoveryLock(services.suggestionsRecovery.busy),
                ),
            ).also(calendar::withLock)
        }
    val reads = session.reads
    var tab by remember { mutableStateOf(initialTab) }
    LaunchedEffect(tab) { onTab(tab) }
    val athlete by reads.selectedAthleteId.collectAsState()
    val athletes by reads.athletes.collectAsState()
    val signInState by signIn.state.collectAsState()
    val planRecoveryState by planRecovery.state.collectAsState()
    val generatorSetupState by generatorSetup.state.collectAsState()
    val spanRecoveryState by timeOff.spanRecovery.state.collectAsState()
    val thresholdState by timeOff.threshold.state.collectAsState()
    val acceptRecoveryState by acceptRecovery.state.collectAsState()
    val suggestionsState by suggestions.state.collectAsState()
    val detailsRecoveryState by detailsRecovery.state.collectAsState()
    // The session's write gate: Replace key, log out and removing an athlete wait for its writes, as on the desktop.
    val locked = lock.locked()

    fun editLocked(): Boolean = lock.isLocked()
    val changes = rememberChangeCount(events)
    var calendarReloads by remember { mutableIntStateOf(0) }
    var handledCalendarReloads by remember { mutableIntStateOf(0) }
    val summaryState by summary.state.collectAsState()
    val shownSuggestions = summaryState.suggestions.takeIf { summaryState.athleteId == athlete } ?: SuggestionsState()
    val suggestionCount = actionableCount(shownSuggestions.context?.suggestions.orEmpty())
    val dashboardState by dashboard.state.collectAsState()

    LaunchedEffect(generator, units) { generator.setUnits(units) }
    LaunchedEffect(suggestions) { followSuggestionWrites(suggestions, events) }

    // A change made on one screen reads the calendar and Dashboard again and marks the analysis out of date.
    DisposableEffect(events) {
        val stop =
            events.followShared(
                { athleteId, folderId -> suggestions.followApplied(athleteId, folderId) },
                { suggestions.markStale() },
                { generator.reload() },
                { calendar.reloadAwayPeriods() },
                reloadCalendar = { calendarReloads++ },
            ) { dashboard.refresh() }
        onDispose { stop() }
    }
    LaunchedEffect(calendar, calendarReloads) {
        if (calendarReloads > handledCalendarReloads) {
            handledCalendarReloads = calendarReloads
            calendar.reloadAfterChange()
        }
    }

    // As the desktop analyses each athlete as they are selected and again after a change made here, for the Dashboard's
    // suggestions card, the sidebar count and the switcher's flags. On the Suggestions page, the page's own analysis is
    // that analysis, so each selection or change costs one, as on the desktop; until the page's setup settles it's unknown
    // whether the page will analyse, so neither starts yet.
    var summaryAnalysed by remember(summary, athlete) { mutableStateOf<Int?>(null) }
    val pageAnalyses =
        when {
            tab != AppTab.SUGGESTIONS -> false
            generatorSetupState.athleteId != athlete || generatorSetupState.busy -> null
            else -> generatorSetupState.ready
        }
    LaunchedEffect(summary, athlete, changes, pageAnalyses) {
        if (summaryAnalysed != changes && pageAnalyses == false) {
            summaryAnalysed = changes
            summary.load(athlete)
        }
    }

    // The page's analysis feeds the summary, keeping the last finished one while the next runs, as the desktop's does.
    LaunchedEffect(summary, suggestions) { followSuggestionsSummary(summary, suggestions) }

    LaunchedEffect(summary, athletes) { summary.keep(athletes) }

    LaunchedEffect(timeOff, tab, athlete, changes) {
        when (tab) {
            AppTab.CALENDAR, AppTab.SETTINGS ->
                inSession(sessionScope) { timeOff.spanRecovery.refresh() }
            else -> Unit
        }
    }

    LaunchedEffect(planRecoveryState.result) {
        events.planRecoveryResult(planRecoveryState.result)
    }

    val spanPending: @Composable () -> Unit = {
        PendingWritesPanel(
            PENDING_SPAN_WRITES,
            spanRecoveryState,
            locked,
            signInState::nameOf,
            {
                sessionScope.launch {
                    timeOff.spanRecovery.check(it)
                    events.emit(AppEvent.RecoverySettled)
                }
            },
            {
                sessionScope.launch {
                    timeOff.spanRecovery.release(it)
                    events.emit(AppEvent.RecoverySettled)
                }
            },
            athlete,
            selectedOnly = true,
        )
    }

    val switchTab: (AppTab) -> Unit = { if (!editLocked()) tab = it }
    val page: @Composable () -> Unit = {
        when {
            tab == AppTab.SETTINGS ->
                SettingsPage(signIn, session, display, chrome, lock) {
                    spanPending()
                    if (generatorSetup.partialHistory) Muted(DEVICE_TIME_OFF_NOTE)
                    TimeOffSection(timeOff.holder)
                }
            tab == AppTab.GENERATE ->
                PlanScreen(
                    generator,
                    generatorSetup,
                    planRecovery,
                    realign,
                    reads.selectedAthleteId,
                    signInState::nameOf,
                    lock,
                    sessionScope,
                    { if (!editLocked()) tab = AppTab.CALENDAR },
                    reloads = changes,
                )
            tab == AppTab.SUGGESTIONS ->
                SuggestionsScreen(
                    suggestions,
                    realign,
                    generatorSetup,
                    services.suggestionsRecovery,
                    lock,
                    scope = sessionScope,
                    athleteName = signInState.nameOf(athlete),
                    timeOff = timeOff.holder,
                    onViewCalendar = { if (!editLocked()) tab = AppTab.CALENDAR },
                ) {
                    AcceptRecoveryPanel(
                        acceptRecoveryState,
                        locked,
                        signInState::nameOf,
                        {
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    afterSuggestionsRecoveryAction(
                                        action = { acceptRecovery.refresh() },
                                        selectionIsCurrent = { reads.selectedAthleteId.value == athlete },
                                        refresh = { generatorSetup.refresh(athlete) },
                                        markStale = { events.emit(AppEvent.RecoverySettled) },
                                        markStaleWhenSelectionMoved = true,
                                    )
                                }
                            }
                        },
                        { id ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    afterSuggestionsRecoveryAction(
                                        action = { acceptRecovery.confirmChecked(id) },
                                        selectionIsCurrent = { reads.selectedAthleteId.value == athlete },
                                        refresh = { generatorSetup.refresh(athlete) },
                                        markStale = { events.emit(AppEvent.RecoverySettled) },
                                        markStaleWhenSelectionMoved = true,
                                    )
                                }
                            }
                        },
                    )
                    PlanRecoveryPanel(
                        planRecoveryState.copy(busy = planRecoveryState.busy || locked),
                        athlete,
                        signInState::nameOf,
                        { id, pendingAthlete, retry ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    afterSuggestionsRecoveryAction(
                                        action = { planRecovery.check(id, pendingAthlete, retry) },
                                        selectionIsCurrent = { reads.selectedAthleteId.value == athlete },
                                        refresh = {
                                            planRecovery.refresh(athlete, preserveFeedback = true)
                                            generatorSetup.refresh(athlete)
                                        },
                                        markStale = {},
                                    )
                                }
                            }
                        },
                        { id, pendingAthlete ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    afterSuggestionsRecoveryAction(
                                        action = { planRecovery.abandon(id, pendingAthlete) },
                                        selectionIsCurrent = { reads.selectedAthleteId.value == athlete },
                                        refresh = {
                                            planRecovery.refresh(athlete, preserveFeedback = true)
                                            generatorSetup.refresh(athlete)
                                        },
                                        markStale = { events.emit(AppEvent.RecoverySettled) },
                                    )
                                }
                            }
                        },
                    )
                    if (acceptRecoveryState.pending.any { it.athleteId == athlete }) {
                        Muted("A suggestion change is pending. Check the unfinished write above before analysing.")
                    }
                    PendingWritesPanel(
                        "These plan-details changes may still arrive. Check the folder before releasing them.",
                        detailsRecoveryState,
                        locked,
                        signInState::nameOf,
                        { write ->
                            if (!editLocked()) {
                                sessionScope.launch(
                                    start = CoroutineStart.UNDISPATCHED,
                                ) {
                                    afterSuggestionsRecoveryAction(
                                        action = { detailsRecovery.check(write) },
                                        selectionIsCurrent = { reads.selectedAthleteId.value == athlete },
                                        refresh = { generatorSetup.refresh(athlete) },
                                        markStale = { events.emit(AppEvent.RecoverySettled) },
                                    )
                                }
                            }
                        },
                        { write ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    afterSuggestionsRecoveryAction(
                                        action = { detailsRecovery.release(write) },
                                        selectionIsCurrent = { reads.selectedAthleteId.value == athlete },
                                        refresh = { generatorSetup.refresh(athlete) },
                                        markStale = { events.emit(AppEvent.RecoverySettled) },
                                    )
                                }
                            }
                        },
                        athlete,
                        selectedOnly = true,
                    )
                    ThresholdRecoveryPanel(
                        thresholdState,
                        locked,
                        signInState::nameOf,
                        timeOff.threshold,
                        sessionScope,
                        athlete,
                        {
                            if (reads.selectedAthleteId.value == athlete) {
                                generatorSetup.refresh(athlete)
                                events.emit(AppEvent.RecoverySettled)
                            }
                        },
                    )
                }
            tab == AppTab.CALENDAR ->
                CalendarScreen(
                    calendar,
                    athleteName = signInState.nameOf(athlete),
                    lock = lock,
                    onManageAway = { if (!editLocked()) tab = AppTab.SETTINGS },
                    pendingPanel = spanPending,
                )
            tab == AppTab.DASHBOARD ->
                DashboardScreen(
                    dashboard,
                    summary,
                    athlete,
                    signInState.nameOf(athlete),
                    { if (!editLocked()) dashboard.refresh() },
                    { if (!editLocked()) tab = it },
                )
            else -> Page("Loading", loading = true) {}
        }
    }
    var updatedAt by remember(athlete) { mutableStateOf<Instant?>(null) }
    LaunchedEffect(dashboardState.loadedAt, chrome.showUpdatedAt) {
        if (chrome.showUpdatedAt && dashboardState.loadedAt != null) updatedAt = Clock.System.now()
    }

    val shortcuts = remember { ShortcutState() }
    val textFocus = remember { TextFocus() }
    val dialogs = remember { OpenDialogs() }
    val runShortcut: (Shortcut) -> Boolean = { shortcut ->
        when (shortcut) {
            is Shortcut.Go -> tab = shortcut.tab
            Shortcut.Refresh ->
                when (tab) {
                    AppTab.DASHBOARD -> dashboard.refresh()
                    AppTab.CALENDAR -> calendar.refresh()
                    AppTab.GENERATE -> generator.load()
                    AppTab.SUGGESTIONS -> suggestions.analyse()
                    AppTab.SETTINGS -> {
                        signIn.refreshNames()
                        timeOff.holder.load()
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
        shortcutFor(press, tab, textFocus.focused, shortcuts.helpOpen, dialogs.open)?.let(runShortcut) ?: false
    }
    DisposableEffect(router) {
        router?.handler = { if (services.keyboardShortcuts) handle(it) else false }
        onDispose { router?.handler = null }
    }
    val keys =
        if (services.keyboardShortcuts && router == null) {
            Modifier.onPreviewKeyEvent { it.type == KeyEventType.KeyDown && handle(it.toPress()) }
        } else {
            Modifier
        }
    CompositionLocalProvider(
        LocalShortcuts provides shortcuts.takeIf { services.keyboardShortcuts },
        LocalTextFocus provides textFocus,
        LocalOpenDialogs provides dialogs,
    ) {
        AppShell(
            session,
            signIn,
            chrome,
            tab,
            { tab = it },
            lock,
            suggestionCount,
            athleteSummaries,
            modifier = keys,
            updatedAt = updatedAt,
            note =
                PLAN_SETTINGS_UNKNOWN.takeIf {
                    generatorSetup.partialHistory && tab == AppTab.DASHBOARD && dashboardState.localRecordMissing
                },
        ) {
            Box(Modifier.fillMaxSize()) {
                page()
                if (services.keyboardShortcuts && shortcuts.helpOpen) {
                    ShortcutList(
                        Modifier.align(Alignment.TopEnd).padding(top = ShortcutSize.listTop, end = pagePadding()),
                        onClose = { shortcuts.helpOpen = false },
                    )
                }
            }
        }
    }
}

/**
 * How the shared screens follow a change made on one of them: each reads the calendar and Dashboard again
 * ([reload]), and marks the analysis out of date ([markStale]) so the Suggestions page shown re-analyses at once, as
 * the page's own reload did before. A plan applied for an athlete is the one Suggestions follows for them
 * ([followApplied]; RR-1); time off, the calendar's spans or a suggestion written read the plan builder's inputs again
 * ([reloadBuilder], C-G4); a holder's own write re-analyses by itself, so [markStale] never marks that one.
 */
internal fun AppEvents.followShared(
    followApplied: (athleteId: String, folderId: Long?) -> Unit,
    markStale: () -> Unit,
    reloadBuilder: () -> Unit,
    reloadAwayPeriods: () -> Unit = {},
    reloadCalendar: () -> Unit = {},
    reload: (stale: Boolean) -> Unit,
): () -> Unit =
    subscribe { event ->
        when (event) {
            is AppEvent.PlanApplied -> {
                followApplied(event.athleteId, event.folderId)
                reloadCalendar()
                reload(false)
            }
            // A Realign change marks the analysis out of date; the page shown reads itself again on the reload.
            AppEvent.RealignChanged -> {
                markStale()
                reloadCalendar()
                reload(false)
            }
            // Time off, the calendar's spans or a plan written elsewhere marks the analysis out of date, as on the
            // desktop, so the Suggestions page shown re-analyses at once; the holder re-analyses its own writes itself.
            AppEvent.TimeOffChanged -> {
                markStale()
                reloadBuilder()
                reloadAwayPeriods()
                reloadCalendar()
                reload(true)
            }
            AppEvent.RecoverySettled -> {
                markStale()
                reloadBuilder()
                reloadCalendar()
                reload(true)
            }
            AppEvent.SpansChanged -> {
                markStale()
                reloadBuilder()
                reload(true)
            }
            // An Away revision accepted there creates and applies a plan: the builder reads the applied plan's record and
            // the names taken again (its own writes never tell of a suggestion).
            AppEvent.SuggestionWritten -> {
                reloadBuilder()
                reloadCalendar()
                reload(true)
            }
            AppEvent.CalendarEdited -> {
                markStale()
                reload(true)
            }
            AppEvent.PlanWritten -> {
                markStale()
                reloadCalendar()
                reload(true)
            }
        }
    }

internal fun AppEvents.planRecoveryResult(result: CreateResult?) {
    if (result != null) emit(AppEvent.RecoverySettled)
}

private suspend fun <T> inSession(
    scope: CoroutineScope,
    load: suspend () -> T,
): T {
    val job = scope.async { load() }
    return try {
        job.await()
    } finally {
        job.cancel()
    }
}

/**
 * Shown on the Dashboard and Calendar when this browser has no record of the applied plan: its planned distances, paces,
 * plan week and season are derived from its workouts with the desktop's defaults, which its own settings may change.
 */
internal const val PLAN_SETTINGS_UNKNOWN = "This plan has no complete shared details, so default-based planned figures may differ."

internal const val DESKTOP_SETTINGS_UNKNOWN =
    "Away periods and legacy injury reports are device-local; older or external plans use device-local effort marks and manual results, so advice may differ."
