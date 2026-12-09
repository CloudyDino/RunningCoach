package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AppEvent
import com.runningcoach.app.AppEvents
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.SessionGraph
import com.runningcoach.app.WriteRecoveries
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.ExpandChevron
import com.runningcoach.ui.components.LocalOpenDialogs
import com.runningcoach.ui.components.LocalTextFocus
import com.runningcoach.ui.components.OpenDialogs
import com.runningcoach.ui.components.SelectButton
import com.runningcoach.ui.components.TextFocus
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.components.watchPointerKind
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ShortcutSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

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
    val display = remember { DisplayHolder(services, scope, connect.localDataCleared) }
    val connectState by connect.state.collectAsState()
    val displayState by display.state.collectAsState()
    RunningCoachTheme(displayState.theme) {
        CompositionLocalProvider(LocalUnits provides displayState.units) {
            Surface(Modifier.fillMaxSize().watchPointerKind(), color = MaterialTheme.colorScheme.background) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    // Phone layouts follow the window's class here as in the browser; the desktop's minimum window
                    // (640×600) is never a phone's today.
                    CompositionLocalProvider(LocalWindowWidth provides maxWidth, LocalWindowSize provides DpSize(maxWidth, maxHeight)) {
                        val session = connectState.session
                        when {
                            session != null -> {
                                // Outside key(session), so a key replace keeps the page; a logout leaves this branch, so a
                                // reconnect opens on initialTab again.
                                var tab by remember { mutableStateOf(initialTab) }
                                key(session) { Shell(session, connect, display, tab, shortcuts) { tab = it } }
                            }
                            connectState.starting -> LaunchScreen()
                            // The shared sign-in page; the desktop pins no note or links under it.
                            else -> SignInFrame(null, emptyList()) { footer -> ConnectScreen(connect, footer) }
                        }
                        connectState.oauthRevokeWarning?.takeIf { !connectState.saving && !connectState.oauthConnecting }?.let { warning ->
                            AlertDialog(
                                onDismissRequest = connect::dismissOAuthRevokeWarning,
                                title = { Text("Access not revoked") },
                                text = { Text(warning) },
                                confirmButton = {
                                    TextButton(onClick = connect::dismissOAuthRevokeWarning) { Text("OK") }
                                },
                            )
                        }
                    }
                }
            }
        }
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
        session,
        scope,
        graph,
        onDeleted = { graph.events.emit(AppEvent.CalendarEdited) },
        onSpansChanged = { graph.events.emit(AppEvent.SpansChanged) },
        onMoved = { graph.events.emit(AppEvent.CalendarEdited) },
    )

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
            AppEvent.CalendarEdited, AppEvent.PlanWritten, AppEvent.SuggestionWritten -> suggestions.markStale()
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
    tab: AppTab,
    router: ShortcutRouter?,
    onTab: (AppTab) -> Unit,
) {
    val sessionScope = remember { connect.sessionScope(session) }
    // The desktop restores a write on failure rather than journalling it, so its services take no recoveries.
    val graph = remember { SessionGraph(session, WriteRecoveries()) }
    val events = graph.events
    val suggestions =
        remember {
            SuggestionsHolder(
                session,
                graph.analysis,
                graph.accept,
                sessionScope,
                graph.threshold,
                graph.revisions,
                graph.planDetails,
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
            )
        }
    val dashboard = remember { DashboardHolder(session, sessionScope, graph.analysis) }
    val summaries = remember { AthleteSummariesHolder(session, sessionScope, suggestions.pendingWritable) }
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
            TimeOffHolder(
                DesktopTimeOffSession(session, graph.availability),
                sessionScope,
            ) { events.emit(AppEvent.TimeOffChanged) }
        }
    DisposableEffect(events) {
        val stop = events.followOnDesktop(suggestions, { generator.load() }, { calendar.reloadAwayPeriods() })
        onDispose { stop() }
    }
    val lock =
        remember {
            // A move's save or a deletion keeps the athlete and the plan shown (move-B RR-2, COR-4).
            LockState(listOf(LockSource(calendar.state, { it.lockHint != null }, { it.lockHint })))
        }
    LaunchedEffect(session) { connect.refreshNames() }
    // Below the Expanded width the sidebar becomes an icon rail.
    val rail = LocalWindowWidth.current < Breakpoints.Expanded
    // Only what can be accepted counts; advisory suggestions are for information (SPEC AC 102).
    val suggestionCount =
        suggestions.state
            .collectAsState()
            .value.context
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
    val screens: @Composable BoxScope.() -> Unit = {
        when (tab) {
            AppTab.DASHBOARD -> DashboardScreen(dashboard, suggestions, connect, onTab)
            AppTab.CALENDAR -> CalendarScreen(calendar, athleteName) { onTab(AppTab.SETTINGS) }
            AppTab.GENERATE -> GeneratorScreen(generator, connect, realign) { onTab(AppTab.CALENDAR) }
            AppTab.SUGGESTIONS ->
                SuggestionsScreen(suggestions, realign, athleteName, { onTab(AppTab.CALENDAR) }, timeOff)
            AppTab.SETTINGS -> SettingsScreen(connect, display, timeOff)
        }
        if (shortcuts.helpOpen) {
            ShortcutList(
                Modifier.align(Alignment.TopEnd).padding(top = ShortcutSize.listTop, end = pagePadding()),
                onClose = { shortcuts.helpOpen = false },
            )
        }
    }
    val window = windowClass
    CompositionLocalProvider(LocalShortcuts provides shortcuts, LocalTextFocus provides textFocus, LocalOpenDialogs provides dialogs) {
        if (window.compact) {
            // The shared phone frame, as the browser's: bottom tabs (a rail when short), top bar and athlete sheet.
            Box(Modifier.fillMaxSize().then(keys)) {
                PhoneShellFrame(session, connect, summaries, lock, window, tab, onTab, suggestionCount, screens)
            }
            return@CompositionLocalProvider
        }
        Row(Modifier.fillMaxSize().then(keys)) {
            Sidebar(
                session,
                connect,
                summaries,
                tab,
                onTab,
                rail,
                suggestionCount,
                lock.lockHint(),
            )
            VerticalDivider(color = MaterialTheme.colorScheme.outline)
            Box(Modifier.weight(1f).fillMaxHeight(), content = screens)
        }
    }
}

/**
 * The desktop shell in a phone-sized window: the shared [PhoneFrame] with the session's athletes, their weeks and the
 * connection in its athlete sheet, around [screens]. Athletes switch only while no move saves or deletion is sent.
 */
@Composable
private fun PhoneShellFrame(
    session: AthleteSession,
    connect: ConnectHolder,
    summaries: AthleteSummariesHolder,
    lock: LockState,
    window: WindowClass,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    suggestionCount: Int,
    screens: @Composable BoxScope.() -> Unit,
) {
    val ids by session.athletes.collectAsState()
    val selected by session.selectedAthleteId.collectAsState()
    val names = connect.state.collectAsState().value
    val weeks by summaries.summaries.collectAsState()
    val status by session.client.status.collectAsState()
    val unlocked = !lock.locked()
    PhoneFrame(
        window,
        tab,
        onTab,
        suggestionCount,
        sheetAthletes(ids, session.ownerId, weeks, names::nameOf),
        selected,
        SheetStatus(status, null),
        enabled = unlocked,
        onSheetOpen = summaries::load,
        onSelectAthlete = { if (unlocked) session.select(it) },
        links = FrameLinks(),
        note = null,
    ) { Box(Modifier.fillMaxSize(), content = screens) }
}

@Composable
private fun Sidebar(
    session: AthleteSession,
    connect: ConnectHolder,
    summaries: AthleteSummariesHolder,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    rail: Boolean,
    suggestionCount: Int,
    lockHint: String?,
) {
    val status by session.client.status.collectAsState()
    AppSidebar(tab, onTab, rail, suggestionCount, status) {
        AthleteSwitcher(
            session,
            connect,
            summaries,
            onManage = { onTab(AppTab.SETTINGS) },
            rail = rail,
            locked = lockHint != null,
            lockedHint = lockHint ?: CalendarHolder.SAVING_MOVE,
        )
    }
}

/**
 * The selected athlete by name with a chevron; opens a menu of every athlete, each with this week's line and attention
 * flag, and a link to manage them (AC 76, SPEC AC 101, 102). Opening it reads the other athletes' weeks again. While
 * [locked], a move's save or a deletion running, it does not open and says so ([lockedHint]), so the athlete and the
 * plan shown stay (move-B RR-2, COR-4).
 */
@Composable
fun AthleteSwitcher(
    session: AthleteSession,
    connect: ConnectHolder,
    athleteSummaries: AthleteSummariesHolder,
    onManage: () -> Unit,
    rail: Boolean,
    locked: Boolean = false,
    lockedHint: String = CalendarHolder.SAVING_MOVE,
) {
    val ids by session.athletes.collectAsState()
    val selected by session.selectedAthleteId.collectAsState()
    val names = connect.state.collectAsState().value
    val summaries by athleteSummaries.summaries.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    val open = {
        expanded = true
        athleteSummaries.load()
    }
    val colors = MaterialTheme.colorScheme
    val index = ids.indexOf(selected).coerceAtLeast(0)
    val flagged = othersFlagged(summaries, selected)
    Box {
        if (rail) {
            // The rail has room only for the avatar over the first name and a chevron.
            Column(
                Modifier
                    .width(48.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.surface)
                    .border(1.dp, if (expanded) colors.primary else colors.outline, MaterialTheme.shapes.medium)
                    .clickable(enabled = !locked, role = Role.Button, onClickLabel = "Switch athlete") { open() }
                    .padding(horizontal = Spacing.xs, vertical = Spacing.s),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Avatar(names.nameOf(selected), athleteColor(index), flag = flagged)
                Text(
                    if (locked) lockedHint else firstName(names.nameOf(selected)),
                    Modifier.padding(top = Spacing.xxs),
                    style = MaterialTheme.typography.caption,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ExpandChevron(expanded, 12.dp, "Switch athlete")
            }
        } else {
            SelectButton(
                names.nameOf(selected),
                { open() },
                expanded = expanded,
                fillWidth = true,
                leading = { Avatar(names.nameOf(selected), athleteColor(index), flag = flagged) },
                enabled = !locked,
                subtitle = if (locked) lockedHint else athleteSubtitle(selected == session.ownerId, ids.size),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = Spacing.ml, vertical = Spacing.ml),
            )
        }
        AppMenu(expanded, { expanded = false }, offset = DpOffset(0.dp, Spacing.s), header = "Athletes") {
            ids.forEachIndexed { i, id ->
                val summary = summaries[id]
                MenuRow(
                    names.nameOf(id),
                    { if (!locked) session.select(id) },
                    selected = id == selected,
                    subtitle = switcherLine(id == session.ownerId, summary),
                    subtitleColor = if (summary?.missedRuns == true) ext.attentionText else MaterialTheme.colorScheme.onSurfaceVariant,
                    leading = { Avatar(names.nameOf(id), athleteColor(i), size = 24.dp, flag = summary?.flagged == true) },
                )
            }
            MenuDivider()
            MenuAction("Manage athletes…", onManage)
        }
    }
}
