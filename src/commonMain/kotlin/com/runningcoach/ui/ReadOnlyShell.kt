package com.runningcoach.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppSession
import com.runningcoach.ui.components.Muted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant

/** Connected browser shell; sign-in owns credentials and the session lifecycle. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadOnlyShell(
    session: AppSession,
    sessionScope: CoroutineScope,
    signIn: SignInHolder<*>,
    display: DisplayHolder,
    chrome: PlatformChrome,
    calendar: CalendarHolder,
    planRecovery: PlanRecovery,
    generator: SharedGeneratorHolder,
    generatorSetup: PlanHistoryGate,
    timeOff: WebTimeOff,
    acceptRecovery: WebAcceptRecovery,
    suggestions: SuggestionsHolder,
    suggestionsRecovery: SuggestionsRecovery,
    detailsRecovery: PendingWrites,
    realign: RealignHolder,
    initialTab: AppTab,
    onTab: (AppTab) -> Unit,
    summary: SuggestionsSummary,
    athleteSummaries: AthleteSummaries,
    dashboard: DashboardHolder,
    events: AppEvents,
    lock: LockState,
) {
    val reads = session.reads
    var tab by remember { mutableStateOf(initialTab) }
    LaunchedEffect(tab) { onTab(tab) }
    val units = LocalUnits.current
    val athlete by reads.selectedAthleteId.collectAsState()
    val athletes by reads.athletes.collectAsState()
    val status by reads.status.collectAsState()
    val signInState by signIn.state.collectAsState()
    val planRecoveryState by planRecovery.state.collectAsState()
    val generatorSetupState by generatorSetup.state.collectAsState()
    val spanRecoveryState by timeOff.spanRecovery.state.collectAsState()
    val thresholdState by timeOff.threshold.state.collectAsState()
    val acceptRecoveryState by acceptRecovery.state.collectAsState()
    val suggestionsState by suggestions.state.collectAsState()
    val detailsRecoveryState by detailsRecovery.state.collectAsState()
    // The session's write gate: Replace key, log out and removing an athlete wait for its writes, as on the desktop.
    val sessionWrites =
        remember(signInState.session) { signInState.session?.writes?.inFlight ?: MutableStateFlow(emptySet<String>()) }
    val writing by sessionWrites.collectAsState()
    val locked = lock.locked()

    fun editLocked(): Boolean = lock.isLocked()
    var refresh by remember { mutableIntStateOf(0) }
    var analysisStale by remember { mutableIntStateOf(0) }
    val summaryState by summary.state.collectAsState()
    val shownSuggestions = summaryState.suggestions.takeIf { summaryState.athleteId == athlete } ?: SuggestionsState()
    val suggestionCount = actionableCount(shownSuggestions.context?.suggestions.orEmpty())
    val dashboardState by dashboard.state.collectAsState()
    // Every change made here, a recovery's outcome and Refresh load the Dashboard again, as they read the calendar again.
    LaunchedEffect(dashboard) { snapshotFlow { refresh }.drop(1).collect { dashboard.refresh() } }
    var error by remember(athlete) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }

    LaunchedEffect(generator, units) { generator.setUnits(units) }

    // A change made on one screen reads the calendar and Dashboard again and marks the analysis out of date.
    DisposableEffect(events) {
        val stop =
            events.followOnWeb(
                { athleteId, folderId -> suggestions.followApplied(athleteId, folderId) },
                { suggestions.markStale() },
                { generator.reload() },
                { calendar.reloadAwayPeriods() },
            ) { stale ->
                refresh++
                if (stale) analysisStale++
            }
        onDispose { stop() }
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
    LaunchedEffect(summary, athlete, analysisStale, pageAnalyses) {
        if (summaryAnalysed != analysisStale && pageAnalyses == false) {
            summaryAnalysed = analysisStale
            summary.load(athlete)
        }
    }

    // The page's analysis feeds the summary, keeping the last finished one while the next runs, as the desktop's does.
    LaunchedEffect(summary, suggestions) { followSuggestionsSummary(summary, suggestions) }

    LaunchedEffect(summary, athletes) { summary.keep(athletes) }

    LaunchedEffect(timeOff, tab, athlete, refresh) {
        when (tab) {
            AppTab.CALENDAR, AppTab.SETTINGS -> inSession(sessionScope) { timeOff.spanRecovery.refresh() }
            else -> Unit
        }
    }

    LaunchedEffect(planRecoveryState.result) {
        if (planRecoveryState.result != null) {
            suggestions.markStale()
            refresh++
            analysisStale++
        }
    }

    val spanPending: @Composable () -> Unit = {
        PendingWritesPanel(
            PENDING_SPAN_WRITES,
            spanRecoveryState,
            locked,
            signInState::nameOf,
            { sessionScope.launch { timeOff.spanRecovery.check(it) } },
            { sessionScope.launch { timeOff.spanRecovery.release(it) } },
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
                    Muted(WEB_TIME_OFF_NOTE)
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
                    reloads = refresh,
                )
            tab == AppTab.SUGGESTIONS ->
                SuggestionsScreen(
                    suggestions,
                    realign,
                    generatorSetup,
                    suggestionsRecovery,
                    lock,
                    scope = sessionScope,
                    athleteName = signInState.nameOf(athlete),
                    timeOff = timeOff.holder,
                    onViewCalendar = { if (!editLocked()) tab = AppTab.CALENDAR },
                ) {
                    WebAcceptRecoveryPanel(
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
                                        markStale = {
                                            suggestions.markStale()
                                            refresh++
                                        },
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
                                        markStale = {
                                            suggestions.markStale()
                                            refresh++
                                        },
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
                                        markStale = {
                                            suggestions.markStale()
                                            refresh++
                                        },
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
                                        markStale = {
                                            suggestions.markStale()
                                            refresh++
                                        },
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
                                        markStale = {
                                            suggestions.markStale()
                                            refresh++
                                        },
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
                                        markStale = {
                                            suggestions.markStale()
                                            refresh++
                                        },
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
                                suggestions.markStale()
                                refresh++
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
                    { if (!editLocked()) refresh++ },
                    { if (!editLocked()) tab = it },
                )
            else -> Page("Loading", loading = true) {}
        }
    }
    var updatedAt by remember(athlete) { mutableStateOf<Instant?>(null) }
    LaunchedEffect(dashboardState.loadedAt) {
        if (dashboardState.loadedAt != null) updatedAt = Clock.System.now()
    }

    AppShell(
        session,
        signIn,
        chrome,
        tab,
        { tab = it },
        lock,
        suggestionCount,
        athleteSummaries,
        updatedAt = updatedAt,
        note = PLAN_SETTINGS_UNKNOWN.takeIf { tab == AppTab.DASHBOARD && dashboardState.localRecordMissing },
        page = page,
    )
}

/**
 * How the browser's screens follow a change made on one of them: each reads the calendar and Dashboard again
 * ([reload]), and marks the analysis out of date ([markStale]) so the Suggestions page shown re-analyses at once, as
 * the page's own reload did before. A plan applied for an athlete is the one Suggestions follows for them
 * ([followApplied]; RR-1); time off, the calendar's spans or a suggestion written read the plan builder's inputs again
 * ([reloadBuilder], C-G4); a holder's own write re-analyses by itself, so [markStale] never marks that one.
 */
internal fun AppEvents.followOnWeb(
    followApplied: (athleteId: String, folderId: Long?) -> Unit,
    markStale: () -> Unit,
    reloadBuilder: () -> Unit,
    reloadAwayPeriods: () -> Unit = {},
    reload: (stale: Boolean) -> Unit,
): () -> Unit =
    subscribe { event ->
        when (event) {
            is AppEvent.PlanApplied -> {
                followApplied(event.athleteId, event.folderId)
                reload(false)
            }
            // A Realign change marks the analysis out of date; the page shown reads itself again on the reload.
            AppEvent.RealignChanged -> {
                markStale()
                reload(false)
            }
            // Time off, the calendar's spans or a plan written elsewhere marks the analysis out of date, as on the
            // desktop, so the Suggestions page shown re-analyses at once; the holder re-analyses its own writes itself.
            AppEvent.TimeOffChanged -> {
                markStale()
                reloadBuilder()
                reloadAwayPeriods()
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
                reload(true)
            }
            AppEvent.CalendarEdited, AppEvent.PlanWritten -> {
                markStale()
                reload(true)
            }
        }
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

/** The widest the calendar's plan picker grows, as on the desktop. */
private val PlanPickerWidth = 340.dp

/**
 * Shown on the Dashboard and Calendar when this browser has no record of the applied plan: its planned distances, paces,
 * plan week and season are derived from its workouts with the desktop's defaults, which its own settings may change.
 */
internal const val PLAN_SETTINGS_UNKNOWN = "This plan has no complete shared details, so default-based planned figures may differ."

internal const val DESKTOP_SETTINGS_UNKNOWN =
    "Away periods and legacy injury reports are device-local; older or external plans use device-local effort marks and manual results, so advice may differ."
