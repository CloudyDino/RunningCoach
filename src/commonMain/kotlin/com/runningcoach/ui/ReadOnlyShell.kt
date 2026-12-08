package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PENDING_CALENDAR_EDIT
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.BottomSheet
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.Dropdown
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.ExpandChevron
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.LocalPanelBare
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.SelectButton
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.YearMonth
import kotlinx.datetime.format
import kotlinx.datetime.minusMonth
import kotlinx.datetime.plusMonth
import kotlin.time.Clock
import kotlin.time.Instant

private const val DESKTOP_DOWNLOAD = "https://github.com/CloudyDino/RunningCoach/releases"
private const val PRIVACY_PAGE = "privacy.html"
private const val DESKTOP_RECOMMENDED = "For everyday use, the desktop app is recommended."
private val AthleteRailWidth = 48.dp
private val AthleteBorderWidth = 1.dp
private val AthleteChevronSize = 12.dp
private val AthleteMenuAvatarSize = 24.dp
private val MenuOffsetX = 0.dp

/** Connected browser shell; sign-in owns credentials and the session lifecycle. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReadOnlyShell(
    reads: AthleteReads,
    preferences: suspend (String, Long?) -> AppPreferences?,
    sessionScope: CoroutineScope,
    signIn: SignInHolder<*>,
    initialUnits: Units?,
    initialUnitsError: String?,
    saveUnits: (Units) -> Unit,
    recovery: CalendarRecovery,
    actions: WebCalendarActions,
    planRecovery: WebPlanRecovery,
    generator: SharedGeneratorHolder,
    generatorSetup: WebGeneratorSetup,
    timeOff: WebTimeOff,
    acceptRecovery: WebAcceptRecovery,
    suggestions: WebSuggestionsHolder,
    detailsRecovery: PendingWrites,
    realign: RealignHolder,
    initialTheme: ThemeMode = ThemeMode.SYSTEM,
    saveTheme: (ThemeMode) -> Unit = {},
    initialTab: AppTab = AppTab.DASHBOARD,
    onTab: (AppTab) -> Unit = {},
    summary: WebSuggestionsSummary? = null,
    athleteSummaries: AthleteSummaries? = null,
) {
    var tab by remember { mutableStateOf(initialTab) }
    LaunchedEffect(tab) { onTab(tab) }
    var units by remember { mutableStateOf(initialUnits ?: Units.MILES) }
    var unitsChosen by remember { mutableStateOf(initialUnits != null) }
    var unitsError by remember { mutableStateOf(initialUnitsError) }
    val athlete by reads.selectedAthleteId.collectAsState()
    val athletes by reads.athletes.collectAsState()
    val status by reads.status.collectAsState()
    val signInState by signIn.state.collectAsState()
    val recoveryState by recovery.state.collectAsState()
    val planRecoveryState by planRecovery.state.collectAsState()
    val generatorSetupState by generatorSetup.state.collectAsState()
    val generatorWrites by generator.writeLaunches.collectAsState()
    val generatorChanges by generator.changes.collectAsState()
    val editState by actions.state.collectAsState()
    val editStatus by actions.editStatus.collectAsState()
    val changes by actions.changes.collectAsState()
    val timeOffChanges by timeOff.changes.collectAsState()
    val spanRecoveryState by timeOff.spanRecovery.state.collectAsState()
    val thresholdState by timeOff.threshold.state.collectAsState()
    val acceptRecoveryState by acceptRecovery.state.collectAsState()
    val suggestionsState by suggestions.state.collectAsState()
    val suggestionsChanges by suggestions.changes.collectAsState()
    val detailsRecoveryState by detailsRecovery.state.collectAsState()
    // The session's write gate: Replace key, log out and removing an athlete wait for its writes, as on the desktop.
    val sessionWrites =
        remember(signInState.session) { signInState.session?.writes?.inFlight ?: MutableStateFlow(emptySet<String>()) }
    val writing by sessionWrites.collectAsState()
    val locked =
        editState.lockHint != null ||
            editState.retrying ||
            editState.loose?.saving == true ||
            editStatus.loading ||
            planRecoveryState.busy ||
            acceptRecoveryState.busy ||
            detailsRecoveryState.busy ||
            suggestionsState.writing ||
            generatorSetupState.busy ||
            generatorWrites > 0

    fun editLocked(): Boolean =
        actions.state.value.lockHint != null ||
            actions.state.value.retrying ||
            actions.state.value.loose
                ?.saving == true ||
            actions.editStatus.value.loading ||
            planRecovery.state.value.busy ||
            acceptRecovery.state.value.busy ||
            detailsRecovery.state.value.busy ||
            suggestions.state.value.writing ||
            generatorSetup.state.value.busy ||
            generator.writeLaunches.value > 0
    var month by remember(athlete) { mutableStateOf<YearMonth?>(null) }
    // The plan the calendar shows, null for the applied one, as the desktop's plan picker chooses it.
    var folder by remember(athlete) { mutableStateOf<Long?>(null) }
    var selection by remember(athlete, month, folder) { mutableStateOf<CalendarSelection?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var reportTarget by remember(athlete) { mutableStateOf<Pair<String, Long>?>(null) }
    var analysisStale by remember { mutableIntStateOf(0) }
    val summaryState by (summary?.state ?: remember { MutableStateFlow(WebSuggestionsSummaryState()) }).collectAsState()
    val shownSuggestions = summaryState.suggestions.takeIf { summaryState.athleteId == athlete } ?: SuggestionsState()
    val suggestionCount = actionableCount(shownSuggestions.context?.suggestions.orEmpty())
    var name by remember(athlete) { mutableStateOf<String?>(null) }
    var dashboard by remember(athlete, refresh) { mutableStateOf<ReadOnlyDashboard?>(null) }
    var calendar by remember(athlete, month, folder, refresh) { mutableStateOf<CalendarState?>(null) }
    // While another month or a refresh loads, the last grid stays under the page's loading line, as on the desktop.
    var lastCalendar by remember(athlete) { mutableStateOf<CalendarState?>(null) }
    val shownCalendar = calendar ?: lastCalendar?.copy(month = month ?: lastCalendar?.month)
    var error by remember(athlete) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var theme by remember { mutableStateOf(initialTheme) }
    var themeError by remember { mutableStateOf<String?>(null) }
    val uri = LocalUriHandler.current

    fun report(error: IntervalsApiException): String {
        println("Read failed: IntervalsApiException HTTP ${error.status ?: "network"}")
        return browserReadErrorText(error, signInState.oauth, reads.athleteIds.drop(1), signInState::nameOf)
    }
    val views =
        remember(reads, preferences, signInState.oauth, signInState.athleteNames) {
            ReadOnlyViews(reads, preferences, { Clock.System.now() }, ::report)
        }

    LaunchedEffect(generator, units) { generator.setUnits(units) }

    LaunchedEffect(reads) {
        if (!unitsChosen) {
            try {
                val owner = inSession(sessionScope) { reads.athlete(reads.ownerId) }
                if (!unitsChosen) units = preferredUnits(owner.measurementPreference)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("Could not read owner units: ${e::class.simpleName}")
                if (!unitsChosen) unitsError = "Could not read your distance units from intervals.icu; choose them here."
            }
        }
    }

    LaunchedEffect(recovery, tab, athlete, refresh) {
        if (tab == AppTab.CALENDAR) inSession(sessionScope) { recovery.refresh() }
    }

    LaunchedEffect(planRecovery, tab, athlete) {
        if (tab == AppTab.GENERATE || tab == AppTab.SUGGESTIONS) inSession(sessionScope) { planRecovery.refresh(athlete) }
    }

    LaunchedEffect(realign, tab, athlete, refresh, generatorSetupState.ready) {
        if (tab == AppTab.GENERATE && generatorSetupState.athleteId == athlete && generatorSetupState.ready) {
            inSession(sessionScope) { realign.refresh() }
        }
    }

    LaunchedEffect(acceptRecovery, tab, athlete) {
        if (tab == AppTab.SUGGESTIONS) {
            inSession(sessionScope) {
                acceptRecovery.refresh()
                if (reads.selectedAthleteId.value == athlete) generatorSetup.refresh(athlete)
            }
        }
    }

    LaunchedEffect(detailsRecovery, tab, athlete) {
        if (tab == AppTab.SUGGESTIONS) inSession(sessionScope) { detailsRecovery.refresh() }
    }

    LaunchedEffect(generatorSetup, tab, athlete) {
        if (tab == AppTab.GENERATE) inSession(sessionScope) { generatorSetup.refresh(athlete) }
    }

    LaunchedEffect(changes) {
        if (changes > 0) {
            refresh++
            analysisStale++
        }
    }

    LaunchedEffect(generatorChanges) {
        if (generatorChanges > 0) {
            // A plan created and applied here is the one to analyse next, as the desktop follows it.
            suggestions.followApplied()
            refresh++
            analysisStale++
        }
    }

    LaunchedEffect(suggestionsChanges) {
        if (suggestionsChanges > 0) {
            refresh++
            analysisStale++
        }
    }

    WebTimeOffChangeEffect(timeOffChanges) {
        refresh++
        analysisStale++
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
        if (summary != null && summaryAnalysed != analysisStale && pageAnalyses == false) {
            summaryAnalysed = analysisStale
            summary.load(athlete)
        }
    }

    LaunchedEffect(summary, suggestionsState.context, suggestionsState.loading) {
        val context = suggestionsState.context
        if (summary != null &&
            context != null &&
            !suggestionsState.loading &&
            suggestionsState.athleteId == athlete &&
            suggestionsState.selectionEpoch == reads.selectionEpoch
        ) {
            summaryAnalysed = analysisStale
            summary.show(athlete, context)
        }
    }

    LaunchedEffect(summary, athletes) { summary?.keep(athletes) }

    LaunchedEffect(timeOff, tab, athlete, refresh) {
        when (tab) {
            AppTab.CALENDAR, AppTab.SETTINGS -> inSession(sessionScope) { timeOff.spanRecovery.refresh() }
            AppTab.SUGGESTIONS -> inSession(sessionScope) { timeOff.threshold.refresh() }
            else -> Unit
        }
    }

    SideEffect {
        timeOff.calendar.select = { value ->
            selection = value
            calendar?.let { actions.select(null, it) }
        }
    }

    LaunchedEffect(planRecoveryState.result) {
        if (planRecoveryState.result != null) {
            refresh++
            analysisStale++
        }
    }

    LaunchedEffect(athlete) {
        actions.select(null, CalendarState())
    }

    LaunchedEffect(calendar) {
        calendar?.let { loaded ->
            lastCalendar = loaded
            actions.calendarLoaded(loaded)
            timeOff.calendar.calendarLoaded(loaded)
            val current = (selection as? CalendarSelection.Entry)?.entry
            if (current != null) {
                loaded.weeks
                    .flatMap { it.days }
                    .flatMap { it.entries }
                    .firstOrNull { it.sameAs(current) }
                    ?.let { selection = CalendarSelection.Entry(it) }
            }
        }
    }

    LaunchedEffect(reads, athlete, tab, month, folder, refresh) {
        error = null
        if (tab !in listOf(AppTab.DASHBOARD, AppTab.CALENDAR)) return@LaunchedEffect
        if (tab == AppTab.DASHBOARD && dashboard != null || tab == AppTab.CALENDAR && calendar != null) return@LaunchedEffect
        loading = true
        try {
            when (tab) {
                AppTab.DASHBOARD ->
                    inSession(sessionScope) { views.dashboard(athlete) }.let {
                        name = it.athleteName
                        dashboard = it
                    }
                AppTab.CALENDAR ->
                    inSession(sessionScope) { views.calendar(athlete, month, folder) }.let { (n, state) ->
                        name = n
                        calendar = state
                    }
                else -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IntervalsApiException) {
            error = report(e)
        } catch (e: Exception) {
            println("Read failed: ${e::class.simpleName}")
            error = "Couldn't load data from intervals.icu or browser storage. Check your connection and try Refresh."
        } finally {
            loading = false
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
                ReadOnlySettings(
                    signIn,
                    signInState,
                    reads,
                    athletes,
                    units,
                    unitsError,
                    theme,
                    themeError,
                    locked,
                    writing,
                    {
                        spanPending()
                        Muted(WEB_TIME_OFF_NOTE)
                        TimeOffSection(timeOff.holder, TimeOffHolder.ADD_FROM_CALENDAR_ANY_POINTER)
                    },
                    { selected ->
                        try {
                            saveUnits(selected)
                            units = selected
                            unitsChosen = true
                            unitsError = null
                        } catch (e: Exception) {
                            unitsError = "Could not save distance units in this browser."
                        }
                    },
                    { selected ->
                        try {
                            saveTheme(selected)
                            theme = selected
                            themeError = null
                        } catch (e: Exception) {
                            themeError = "Could not save the theme in this browser."
                        }
                    },
                )
            tab == AppTab.GENERATE ->
                WebGenerator(
                    generator,
                    generatorSetupState,
                    planRecoveryState,
                    athlete,
                    signInState.nameOf(athlete),
                    signInState::nameOf,
                    locked,
                    { id, pendingAthlete, retry ->
                        if (!editLocked()) {
                            sessionScope.launch(
                                start = CoroutineStart.UNDISPATCHED,
                            ) {
                                planRecovery.check(id, pendingAthlete, retry)
                                if (reads.selectedAthleteId.value == athlete) {
                                    planRecovery.refresh(athlete, preserveFeedback = true)
                                    generatorSetup.refresh(athlete)
                                }
                            }
                        }
                    },
                    { id, pendingAthlete ->
                        if (!editLocked()) {
                            sessionScope.launch(
                                start = CoroutineStart.UNDISPATCHED,
                            ) {
                                planRecovery.abandon(id, pendingAthlete)
                                if (reads.selectedAthleteId.value == athlete) {
                                    planRecovery.refresh(athlete, preserveFeedback = true)
                                    generatorSetup.refresh(athlete)
                                }
                            }
                        }
                    },
                    { method ->
                        if (!editLocked()) {
                            sessionScope.launch(
                                start = CoroutineStart.UNDISPATCHED,
                            ) { generatorSetup.confirm(athlete, method) }
                        }
                    },
                    {
                        if (!editLocked()) {
                            sessionScope.launch(
                                start = CoroutineStart.UNDISPATCHED,
                            ) { generatorSetup.refresh(athlete) }
                        }
                    },
                    { if (!editLocked()) tab = AppTab.CALENDAR },
                    realign,
                    generatorSetupState.athleteId == athlete &&
                        generatorSetupState.ready &&
                        !generatorSetupState.busy,
                )
            tab == AppTab.SUGGESTIONS ->
                WebSuggestionsPage(
                    suggestions,
                    generatorSetupState,
                    athlete,
                    locked,
                    refresh,
                    { method ->
                        if (!editLocked()) {
                            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                generatorSetup.confirm(athlete, method)
                            }
                        }
                    },
                    {
                        if (!editLocked()) {
                            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                generatorSetup.refresh(athlete)
                                if (reads.selectedAthleteId.value == athlete) refresh++
                            }
                        }
                    },
                    name ?: signInState.nameOf(athlete),
                    realign,
                    { if (!editLocked()) tab = AppTab.CALENDAR },
                    timeOff = timeOff.holder,
                    reporting = reportTarget == (athlete to suggestions.selectionEpoch),
                    isReportCurrent = {
                        reportTarget == (athlete to suggestions.selectionEpoch) &&
                            reads.selectedAthleteId.value == athlete
                    },
                    onCloseReport = {
                        if (reportTarget ==
                            (athlete to suggestions.selectionEpoch)
                        ) {
                            reportTarget = null
                        }
                    },
                    onOpenReport = { if (!editLocked()) reportTarget = athlete to suggestions.selectionEpoch },
                ) {
                    WebAcceptRecoveryPanel(
                        acceptRecoveryState,
                        locked,
                        signInState::nameOf,
                        {
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    acceptRecovery.refresh()
                                    if (reads.selectedAthleteId.value == athlete) generatorSetup.refresh(athlete)
                                    refresh++
                                }
                            }
                        },
                        { id ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    acceptRecovery.confirmChecked(id)
                                    if (reads.selectedAthleteId.value == athlete) generatorSetup.refresh(athlete)
                                    refresh++
                                }
                            }
                        },
                    )
                    WebPlanRecoveryPanel(
                        planRecoveryState.copy(busy = planRecoveryState.busy || locked),
                        athlete,
                        signInState::nameOf,
                        { id, pendingAthlete, retry ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    planRecovery.check(id, pendingAthlete, retry)
                                    if (reads.selectedAthleteId.value == athlete) {
                                        planRecovery.refresh(athlete, preserveFeedback = true)
                                        generatorSetup.refresh(athlete)
                                        refresh++
                                    }
                                }
                            }
                        },
                        { id, pendingAthlete ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    planRecovery.abandon(id, pendingAthlete)
                                    if (reads.selectedAthleteId.value == athlete) {
                                        planRecovery.refresh(athlete, preserveFeedback = true)
                                        generatorSetup.refresh(athlete)
                                        refresh++
                                    }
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
                                    detailsRecovery.check(write)
                                    if (reads.selectedAthleteId.value == athlete) {
                                        generatorSetup.refresh(athlete)
                                        refresh++
                                    }
                                }
                            }
                        },
                        { write ->
                            if (!editLocked()) {
                                sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    detailsRecovery.release(write)
                                    if (reads.selectedAthleteId.value == athlete) {
                                        generatorSetup.refresh(athlete)
                                        refresh++
                                    }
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
                                refresh++
                            }
                        },
                    )
                }
            error != null ->
                Page("Unable to load", loading = loading, actions = {
                    IconAction(AppIcons.Refresh, "Refresh", { refresh++ })
                }) { ErrorText(error.orEmpty()) }
            tab == AppTab.DASHBOARD && dashboard != null ->
                DashboardContent(
                    dashboard!!.state,
                    shownSuggestions,
                    name,
                    { Clock.System.now() },
                    { if (!editLocked()) refresh++ },
                    { if (!editLocked()) tab = it },
                )
            tab == AppTab.CALENDAR && shownCalendar != null ->
                ReadOnlyCalendar(
                    shownCalendar!!,
                    name,
                    selection,
                    { value ->
                        // The previous grid shown while a month loads can't be chosen from.
                        calendar?.let { loaded ->
                            if (!editLocked()) {
                                timeOff.calendar.selectionChanged()
                                selection = value
                                actions.select((value as? CalendarSelection.Entry)?.entry, loaded)
                            }
                        }
                    },
                    {
                        if (!editLocked()) {
                            timeOff.calendar.selectionChanged()
                            actions.select(null, shownCalendar!!)
                            month = it
                        }
                    },
                    { if (!editLocked()) refresh++ },
                    recoveryState,
                    { if (!editLocked()) sessionScope.launch { recovery.refresh() } },
                    { edit -> if (!editLocked()) sessionScope.launch { recovery.confirmChecked(edit) } },
                    actions,
                    editState,
                    editStatus,
                    locked,
                    signInState::nameOf,
                    timeOff,
                    spanPending,
                    { if (!editLocked()) tab = AppTab.SETTINGS },
                    loading = calendar == null,
                    onFolder = { id ->
                        calendar?.let { loaded ->
                            if (!editLocked()) {
                                timeOff.calendar.selectionChanged()
                                actions.select(null, loaded)
                                folder = id.takeIf { it != loaded.appliedPlanId }
                            }
                        }
                    },
                )
            else -> Page("Loading", loading = true) {}
        }
    }
    // The page keeps its state when the window crosses into or out of the phone frame, as a phone turns sideways.
    val movablePage = remember { movableContentOf { content: @Composable () -> Unit -> content() } }
    var phoneNoteDismissed by remember { mutableStateOf(false) }
    var sheetOpen by remember { mutableStateOf(false) }
    var updatedAt by remember(athlete) { mutableStateOf<Instant?>(null) }
    LaunchedEffect(dashboard, calendar) { if (dashboard != null || calendar != null) updatedAt = Clock.System.now() }
    val summaries by (athleteSummaries?.summaries ?: remember { MutableStateFlow(emptyMap<String, AthleteSummary>()) }).collectAsState()

    RunningCoachTheme(theme) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val size = DpSize(maxWidth, maxHeight)
                val window = WindowClass.of(size)
                CompositionLocalProvider(LocalWindowWidth provides maxWidth, LocalWindowSize provides size, LocalUnits provides units) {
                    if (window.compact) {
                        val dashboardNote = tab == AppTab.DASHBOARD && dashboard?.historyMissing == true && !phoneNoteDismissed
                        CompactFrame(
                            window,
                            tab,
                            switchTab,
                            suggestionCount,
                            {
                                AvatarButton(
                                    signInState.nameOf(athlete),
                                    athleteColor(athletes.indexOf(athlete).coerceAtLeast(0)),
                                    othersFlagged(summaries, athlete),
                                    !locked,
                                ) {
                                    sheetOpen = true
                                    athleteSummaries?.load()
                                }
                            },
                            if (dashboardNote) ({ PhoneNote(PLAN_SETTINGS_UNKNOWN) { phoneNoteDismissed = true } }) else null,
                        ) { movablePage(page) }
                        if (sheetOpen) {
                            AvatarSheet(
                                athletes.map { id ->
                                    val summary = summaries[id]
                                    SheetAthlete(
                                        id,
                                        signInState.nameOf(id),
                                        switcherLine(id == reads.ownerId, summary),
                                        summary?.missedRuns == true,
                                        summary?.flagged == true,
                                    )
                                },
                                athlete,
                                { athleteColor(it) },
                                SheetStatus(status, updatedAt),
                                { id -> if (!editLocked()) reads.select(id) },
                                { switchTab(AppTab.SETTINGS) },
                                { switchTab(AppTab.SETTINGS) },
                                { uri.openUri(DESKTOP_DOWNLOAD) },
                                { uri.openUri(PRIVACY_PAGE) },
                            ) { sheetOpen = false }
                        }
                        return@CompositionLocalProvider
                    }
                    val insets = LocalScreenInsets.current
                    val rail = maxWidth < Breakpoints.Expanded
                    Row(Modifier.fillMaxSize().padding(start = insets.start, top = insets.top, end = insets.end, bottom = insets.bottom)) {
                        AppSidebar(tab, switchTab, rail, suggestionCount, status) {
                            ReadOnlyAthleteSwitcher(
                                reads,
                                athletes,
                                athlete,
                                signInState::nameOf,
                                rail,
                                !locked,
                                ::editLocked,
                                athleteSummaries,
                            ) {
                                tab = AppTab.SETTINGS
                            }
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outline)
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Muted(DESKTOP_RECOMMENDED, Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s))
                            if (tab == AppTab.DASHBOARD && dashboard?.historyMissing == true) {
                                Muted(
                                    PLAN_SETTINGS_UNKNOWN,
                                    Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s),
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) { movablePage(page) }
                            Hairline()
                            FlowRow(
                                Modifier.fillMaxWidth().padding(horizontal = Spacing.l, vertical = Spacing.xs),
                                horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                            ) {
                                AppButton(DOWNLOAD_LABEL, { uri.openUri(DESKTOP_DOWNLOAD) }, kind = ButtonKind.GHOST)
                                AppButton(PRIVACY_LABEL, { uri.openUri(PRIVACY_PAGE) }, kind = ButtonKind.GHOST)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyAthleteSwitcher(
    reads: AthleteReads,
    athletes: List<String>,
    athlete: String,
    nameOf: (String) -> String,
    rail: Boolean,
    enabled: Boolean,
    editLocked: () -> Boolean,
    athleteSummaries: AthleteSummaries?,
    onManage: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    // As on the desktop: opening the menu reads every athlete's week again, and the others' flags show on the avatar.
    val summaries by (athleteSummaries?.summaries ?: remember { MutableStateFlow(emptyMap<String, AthleteSummary>()) }).collectAsState()
    val open = {
        expanded = true
        athleteSummaries?.load()
        Unit
    }
    val colors = MaterialTheme.colorScheme
    val index = athletes.indexOf(athlete).coerceAtLeast(0)
    val flagged = othersFlagged(summaries, athlete)
    Box {
        if (rail) {
            Column(
                Modifier
                    .width(AthleteRailWidth)
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.surface)
                    .border(AthleteBorderWidth, if (expanded) colors.primary else colors.outline, MaterialTheme.shapes.medium)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Switch athlete") { open() }
                    .padding(horizontal = Spacing.xs, vertical = Spacing.s),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Avatar(nameOf(athlete), athleteColor(index), flag = flagged)
                Text(
                    firstName(nameOf(athlete)),
                    Modifier.padding(top = Spacing.xxs),
                    style = MaterialTheme.typography.caption,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ExpandChevron(expanded, AthleteChevronSize, "Switch athlete")
            }
        } else {
            SelectButton(
                nameOf(athlete),
                { open() },
                expanded = expanded,
                enabled = enabled,
                fillWidth = true,
                leading = { Avatar(nameOf(athlete), athleteColor(index), flag = flagged) },
                subtitle = athleteSubtitle(athlete == reads.ownerId, athletes.size),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = Spacing.ml, vertical = Spacing.ml),
            )
        }
        AppMenu(expanded, { expanded = false }, offset = DpOffset(MenuOffsetX, Spacing.s), header = "Athletes") {
            athletes.forEachIndexed { i, id ->
                val summary = summaries[id]
                MenuRow(
                    nameOf(id),
                    { if (!editLocked()) reads.select(id) },
                    selected = id == athlete,
                    subtitle = switcherLine(id == reads.ownerId, summary),
                    subtitleColor = if (summary?.missedRuns == true) ext.attentionText else MaterialTheme.colorScheme.onSurfaceVariant,
                    leading = { Avatar(nameOf(id), athleteColor(i), size = AthleteMenuAvatarSize, flag = summary?.flagged == true) },
                )
            }
            MenuDivider()
            MenuAction("Manage athletes…") { if (!editLocked()) onManage() }
        }
    }
}

@Composable
private fun ReadOnlySettings(
    signIn: SignInHolder<*>,
    state: SignInState<*>,
    reads: AthleteReads,
    athletes: List<String>,
    units: Units,
    unitsError: String?,
    theme: ThemeMode,
    themeError: String?,
    locked: Boolean,
    writing: Set<String>,
    timeOff: @Composable () -> Unit,
    onUnits: (Units) -> Unit,
    onTheme: (ThemeMode) -> Unit,
) {
    // Below the Expanded width each section's title sits above its controls.
    val stacked = LocalWindowWidth.current < Breakpoints.Expanded
    Page("Settings") {
        Section("Account", "Your connected intervals.icu account.", stacked) {
            AccountSection(signIn, state, reads.ownerId, writing = locked || writing.isNotEmpty(), removeDetail = WEB_REMOVE_DETAIL)
            if (signIn.offersRemember) {
                RememberChoice(state.rememberCredentials, enabled = !state.loggingOut, onChange = signIn::setRememberCredentials)
            }
        }
        Hairline()
        Section(
            "Athletes",
            "Athletes you coach. Your connection must be able to read each one; RunningCoach checks when you add them.",
            stacked,
        ) {
            AthleteRows(signIn, state, reads.ownerId, athletes) { !locked && it !in writing }
        }
        Hairline()
        Section("Time off and injuries", "Time off from intervals.icu and this app.", stacked) { timeOff() }
        Hairline()
        Section("Display", null, stacked) {
            unitsError?.let { ErrorText(it) }
            themeError?.let { ErrorText(it) }
            DisplayChoices(units, theme, onUnits, onTheme)
        }
        AiAndAboutSections(stacked, signIn.deviceName)
        // A phone has no line above every page, so the advice sits here.
        if (windowClass.compact) Muted(DESKTOP_RECOMMENDED)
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

@Composable
internal fun ReadOnlyCalendar(
    state: CalendarState,
    name: String?,
    selection: CalendarSelection?,
    onSelection: (CalendarSelection?) -> Unit,
    onMonth: (YearMonth) -> Unit,
    onRefresh: () -> Unit,
    recovery: CalendarRecoveryState,
    onCheck: () -> Unit,
    onConfirmChecked: (CalendarPendingEdit) -> Unit,
    actions: WebCalendarActions,
    editState: CalendarState,
    editStatus: WebCalendarEditStatus,
    locked: Boolean,
    athleteName: (String) -> String,
    timeOff: WebTimeOff,
    spanPending: @Composable () -> Unit,
    onManageAway: () -> Unit,
    loading: Boolean = false,
    onFolder: (Long) -> Unit = {},
) {
    val month = state.month ?: return
    val spans = timeOff.calendar
    val spanState by spans.state.collectAsState()
    val editing by spans.spans.state.collectAsState()
    val gesturesOpen =
        !locked && !loading && editState.move?.open != true && editState.delete?.open != true && editState.loose?.open != true
    val shownPlanChanges = shownMove(editState.move, state.weeks) { actions.draggable(it, state) }
    val shownLooseChanges = shownLooseMove(editState.loose, state.weeks) { actions.draggable(it, state) }
    val shownChanges = shownPlanChanges + shownLooseChanges
    val width = LocalWindowWidth.current
    // In a phone frame the month is an agenda, day by day, and the detail a bottom sheet (PLAN phase 4).
    val phone = windowClass.compact
    // As on the desktop: from the Wide width the detail docks beside the grid, showing today's or the next workout until
    // one is chosen or it is closed (CA-12); below it, it overlays the grid, whose weeks become strips.
    val docked = !phone && width >= Breakpoints.Wide
    var dismissed by remember(month) { mutableStateOf(false) }
    val shown =
        selection
            ?: state.today
                ?.takeIf { docked && !dismissed }
                ?.let { defaultEntry(state.weeks, it) }
                ?.let(CalendarSelection::Entry)
    // Unlike a chosen chip, the docked default entry starts no edit checks: on the web they can start browser history.
    val close = {
        dismissed = true
        onSelection(null)
    }
    val escape = {
        val move = editState.move
        val delete = editState.delete
        val loose = editState.loose
        when {
            spans.spans.state.value.open -> spans.selectionChanged()
            move?.saving == true || delete?.deleting == true || loose?.saving == true -> Unit
            loose?.open == true -> actions.cancelLoose()
            delete?.open == true -> actions.cancelDelete()
            move?.open == true -> actions.cancelMove()
            else -> close()
        }
    }
    val editor = editing.editor
    // The agenda's long-press range, marked while dragged and then offered to the time-off editor by its bar.
    var range by remember(month) { mutableStateOf<RangeDrag?>(null) }
    var ranging by remember { mutableStateOf(false) }
    val markRange = { kind: SpanKind ->
        val days = range?.days
        range = null
        if (days != null && gesturesOpen) {
            spans.startRange(days.start)
            spans.rangeTo(days.endInclusive)
            spans.endRange()
            spans.spans.setKind(kind)
        }
    }
    // The agenda brings today's week into view once each month with today loads, and again on Today.
    var todayRequests by remember { mutableIntStateOf(0) }
    var scrolledMonth by remember { mutableStateOf<YearMonth?>(null) }
    LaunchedEffect(phone, month, loading) {
        if (phone && !loading && scrolledMonth != month) {
            scrolledMonth = month
            todayRequests++
        }
    }
    val detail: (@Composable () -> Unit)? =
        when {
            editor != null -> {
                { SpanEditorSection(editor, spans.spans) }
            }
            shown is CalendarSelection.Entry -> {
                { WebWorkoutDetail(shown.entry, state, close, actions, editState, editStatus) }
            }
            shown is CalendarSelection.Span -> {
                {
                    SpanDetail(
                        shown.entry,
                        spans.spans,
                        editing.removal?.takeIf { it.span.eventId == shown.entry.span.eventId },
                        spanState.receipt,
                        close,
                        spans::edit,
                        spans::delete,
                        onManageAway,
                    )
                }
            }
            else -> null
        }
    Box(Modifier.fillMaxHeight()) {
        Page(
            month.format(Dates.monthYear),
            context = name,
            loading = loading,
            // Month navigation sits by the title it changes (SPEC AC 111).
            titleActions = {
                IconAction(AppIcons.ChevronLeft, "Previous month", { onMonth(month.minusMonth()) }, enabled = !locked)
                IconAction(AppIcons.ChevronRight, "Next month", { onMonth(month.plusMonth()) }, enabled = !locked)
                // Today on the month already shown reads nothing again.
                AppButton(
                    "Today",
                    {
                        val today = state.today?.let { YearMonth(it.year, it.month) }
                        when {
                            today != null && today != month -> onMonth(today)
                            phone -> todayRequests++
                        }
                    },
                    enabled = !locked,
                )
            },
            actions = {
                IconAction(AppIcons.Refresh, "Refresh", onRefresh, enabled = !locked && !loading)
                if (state.folders.isNotEmpty()) {
                    val shownFolder = state.folders.firstOrNull { it.id == state.selectedFolderId }
                    // No other plan while a move saves or a deletion is sent, so its outcome stays in view (COR-4).
                    editState.lockHint?.let { Muted(it, Modifier.align(Alignment.CenterVertically)) }
                    Dropdown<FolderSnapshot?>(
                        state.folders,
                        shownFolder,
                        { f -> f?.let { pickerLabel(it, state.methods[it.id]) } ?: "No plan" },
                        { f -> f?.let { onFolder(it.id) } },
                        Modifier.widthIn(max = PlanPickerWidth),
                        prefix = "Plan",
                        enabled = !locked,
                        subtitleOf = { f -> "Applied".takeIf { f != null && f.id == state.appliedPlanId } },
                    )
                }
            },
            footer =
                range?.days?.takeIf { phone && !ranging && gesturesOpen && editor == null }?.let { days ->
                    { AgendaRangeBar(days, { markRange(SpanKind.HOLIDAY) }, { markRange(SpanKind.INJURED) }, { range = null }) }
                },
            // The month, its arrows and Today stay in view over the agenda, which opens on today's week.
            pinnedHeader = phone,
        ) {
            val strides = state.weeks.any { w -> w.days.any { d -> d.entries.any { it.zone == Zone.STRIDE } } }
            // The agenda's cards name their zones, so a phone has no legend.
            if (!phone) Legend(width >= Breakpoints.Medium, strides)
            recovery.message?.let { Muted(it) }
            editState.retryError?.let { ErrorText(it) }
            if (shown !is CalendarSelection.Entry) editStatus.error?.let { ErrorText(it) }
            state.unfinishedDeletes.forEach { UnfinishedDeleteNotice(it, editState.retrying, actions) }
            if (recovery.pending.isNotEmpty()) {
                Muted(PENDING_CALENDAR_EDIT)
                recovery.pending.groupBy { it.athleteId }.forEach { (athleteId, pending) ->
                    Text(athleteName(athleteId), style = MaterialTheme.typography.titleSmall)
                    pending.forEach { edit ->
                        Panel(Modifier.fillMaxWidth()) {
                            Text(edit.label, style = MaterialTheme.typography.bodyMedium)
                            Muted("Check this athlete's calendar. The earlier request could still arrive after release.")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                                AppButton("Check again", onCheck, enabled = !recovery.busy && !locked)
                                AppButton(
                                    "I've checked intervals.icu — release",
                                    { onConfirmChecked(edit) },
                                    enabled = !recovery.busy && !locked,
                                )
                            }
                        }
                    }
                }
            }
            spanPending()
            spanState.notice?.let { Notice(it, tone = Tone.ATTENTION) }
            if (state.awayUnreadable) Muted(PLAN_SETTINGS_UNKNOWN)
            (state.calendar as? FolderCalendar.Misaligned)?.let { Notice(it.error, tone = Tone.ATTENTION) }
            state.error?.let { ErrorText(it) }
            if (phone) {
                CalendarAgenda(
                    previewWeeks(state.weeks, shownChanges),
                    shown,
                    Modifier.fillMaxWidth(),
                    onSelection,
                    { gesturesOpen && actions.draggable(it, state) },
                    range?.days,
                    DayGestures(
                        {
                            if (gesturesOpen) {
                                range = null
                                spans.clickDay(it)
                            }
                        },
                        {
                            if (gesturesOpen) {
                                range = RangeDrag(it, it)
                                ranging = true
                            }
                        },
                        // Over a week's header or a span's row the range keeps its last day.
                        { day -> day?.let { range = range?.copy(to = it) } },
                        { ranging = false },
                    ),
                    todayRequests,
                ) { entry, date ->
                    // As a chip dropped on the grid: the workout opens with the move to that day checked.
                    if (gesturesOpen && date != null && date != entry.date) {
                        onSelection(CalendarSelection.Entry(entry))
                        actions.drop(entry, date, state)
                    }
                }
                if (state.weeks.isEmpty() && !loading) Muted("Nothing on the calendar for this month.")
                return@Page
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
                MonthGridView(
                    previewWeeks(state.weeks, shownChanges),
                    shown,
                    strips = !docked,
                    Modifier.weight(1f),
                    onSelection,
                    { gesturesOpen && actions.draggable(it, state) },
                    shownChanges,
                    spanState.range?.days,
                    DayGestures(
                        { if (gesturesOpen) spans.clickDay(it) },
                        { if (gesturesOpen) spans.startRange(it) },
                        spans::rangeTo,
                        spans::endRange,
                    ),
                ) { entry, date ->
                    if (gesturesOpen && date != null && date != entry.date) {
                        onSelection(CalendarSelection.Entry(entry))
                        actions.drop(entry, date, state)
                    }
                }
                if (docked) {
                    Box(Modifier.width(DrawerWidth)) {
                        if (detail == null) {
                            Panel(Modifier.fillMaxWidth()) {
                                Cap("Workout")
                                Muted("Select a workout to see its steps and how it went.", small = false)
                            }
                        } else {
                            detail()
                        }
                    }
                }
            }
            if (state.weeks.isEmpty() && !loading) Muted("Nothing on the calendar for this month.")
        }
        if (phone && detail != null) {
            // A tap outside, Back or Esc closes an open picker, check or editor first, sending nothing, then the sheet.
            BottomSheet(escape) { CompositionLocalProvider(LocalPanelBare provides true) { detail() } }
        } else if (!docked && detail != null) {
            Scrim(close)
            val pad = pagePadding()
            OverlayDrawer(
                if (editor != null) SpanEditor::class else shown,
                listOf(
                    editState.move?.let { it.picking to (it.preview != null) },
                    editState.delete?.preview != null,
                    editing.removal != null,
                    editState.loose?.let { it.picking to (it.preview != null) },
                ),
                escape,
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(start = pad, top = DrawerTop, end = pad, bottom = pad)
                    .widthIn(max = DrawerWidth),
                detail,
            )
        }
    }
}

/** The shared workout detail with the web app's checks, notices and edits as its actions. */
@Composable
private fun WebWorkoutDetail(
    entry: DayEntry,
    state: CalendarState,
    onClose: () -> Unit,
    actions: WebCalendarActions,
    editState: CalendarState,
    editStatus: WebCalendarEditStatus,
) {
    WorkoutDetail(entry, onClose, state.deviations[entry.workout?.id].orEmpty()) {
        if (editStatus.loading) Muted("Checking this workout…")
        editStatus.notice?.let { Muted(it) }
        editStatus.error?.let { ErrorText(it) }
        if (editStatus.external) {
            Muted(
                "This plan's details aren't in intervals.icu yet, so it's checked as an outside plan. A new plan, revision or realign in the desktop app can enable full checks.",
            )
            if (editState.move?.preview == null && editState.delete?.preview == null) Muted(DESKTOP_SETTINGS_UNKNOWN)
        }
        if (editStatus.needsMethod) {
            Muted(methodQuestion(null))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                MethodId.entries.forEach { method ->
                    AppButton(method.displayName, { actions.chooseMethod(method) })
                }
            }
        }
        if (editStatus.needsHistory) {
            Muted(
                "RunningCoach on the web keeps its own record of your changes in this browser. Changes made in the desktop app, or before this browser's data was cleared, aren't known here.",
            )
            Muted(
                "Edit this plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.",
            )
            AppButton("Continue", { actions.startHistory() })
        }
        if (editState.move?.preview != null || editState.delete?.preview != null) {
            Muted(
                "Away periods set only in the desktop app aren't known here. Add them in intervals.icu.",
            )
            if (editStatus.external) Muted(DESKTOP_SETTINGS_UNKNOWN)
            Muted(
                "Edit this plan in only one place at a time. Changes elsewhere between checking and saving may be overwritten.",
            )
        }
        if (editState.delete?.open != true) editState.move?.let { MoveSection(it, actions) }
        if (editState.move?.open != true) editState.delete?.let { DeleteSection(it, actions) }
        editState.loose?.let { LooseWorkoutSection(it, state.weeks, actions) }
    }
}

/** The widest the calendar's plan picker grows, as on the desktop. */
private val PlanPickerWidth = 340.dp

/**
 * Shown on the Dashboard and Calendar when this browser has no record of the applied plan: its planned distances, paces,
 * plan week and season are derived from its workouts with the desktop's defaults, which its own settings may change.
 */
internal const val PLAN_SETTINGS_UNKNOWN = "Some plan settings are only known to the desktop app, so planned figures may differ."

internal const val DESKTOP_SETTINGS_UNKNOWN =
    "Settings saved only in the desktop app (ceiling, injury reports, hard efforts and races) aren't known here, so warnings may be fewer."
