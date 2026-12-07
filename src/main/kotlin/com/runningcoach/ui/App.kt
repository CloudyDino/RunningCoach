package com.runningcoach.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.compositionLocalOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.AppInfo
import com.runningcoach.data.ConnectionStatus
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.ExpandChevron
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.LocalOpenDialogs
import com.runningcoach.ui.components.LocalTextFocus
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.OpenDialogs
import com.runningcoach.ui.components.SelectButton
import com.runningcoach.ui.components.TextFocus
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.components.topGlow
import com.runningcoach.ui.theme.ExtendedColors
import com.runningcoach.ui.theme.Motion
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ShortcutSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.badge
import com.runningcoach.ui.theme.brand
import com.runningcoach.ui.theme.caption
import com.runningcoach.ui.theme.ext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Top-level pages shown once connected, in sidebar order. */
enum class AppTab(
    val title: String,
    val icon: ImageVector,
) {
    DASHBOARD("Dashboard", AppIcons.Dashboard),
    CALENDAR("Calendar", AppIcons.Calendar),
    GENERATE("Plan", AppIcons.Plan),
    SUGGESTIONS("Suggestions", AppIcons.Suggestions),
    SETTINGS("Settings", AppIcons.Settings),
}

/** Window width classes at which layouts change; each use says what changes there. See the design spec. */
object Breakpoints {
    val Compact = 640.dp
    val Medium = 900.dp
    val Expanded = 1000.dp
    val Wide = 1180.dp
}

/** The window's current width, for layout decisions below the shell. */
val LocalWindowWidth = compositionLocalOf { 1280.dp }

private val SidebarWidth = 236.dp
private val RailWidth = 64.dp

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
    val display = remember { DisplayHolder(services, scope) }
    val connectState by connect.state.collectAsState()
    val displayState by display.state.collectAsState()
    RunningCoachTheme(displayState.theme) {
        CompositionLocalProvider(LocalUnits provides displayState.units) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalWindowWidth provides maxWidth) {
                        val session = connectState.session
                        when {
                            session != null -> {
                                // Outside key(session), so a key replace keeps the page; a logout leaves this branch, so a
                                // reconnect opens on initialTab again.
                                var tab by remember { mutableStateOf(initialTab) }
                                key(session) { Shell(session, connect, display, tab, shortcuts) { tab = it } }
                            }
                            connectState.starting -> LaunchScreen()
                            else -> ConnectScreen(connect)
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

/** Shown for the moment it takes to read the stored key and athletes, so Connect never flashes on a reconnect. */
@Composable
fun LaunchScreen() {
    Box(Modifier.fillMaxSize().topGlow(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
            Brand(size = 18)
            LinearProgressIndicator(
                Modifier.width(160.dp).height(2.dp).clip(CircleShape),
                color = ext.data2,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Muted("Opening your account…")
        }
    }
}

/** The brand mark: a dot in the intervals.icu red and the app name at [size] sp. */
@Composable
fun Brand(
    showName: Boolean = true,
    size: Int = 15,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(ext.brand))
        if (showName) Text(AppInfo.NAME, style = MaterialTheme.typography.brand(size))
    }
}

/**
 * The session's calendar on [scope]: a plan written, a move saved, a workout deleted or a sick, injured or holiday entry
 * changed there marks [suggestions]' analysis out of date (availability SPEC AC 105); a sick, injured or holiday entry
 * changed there also runs [reloadBuilder], so the plan builder reads the spans it plans around again (SPEC D11, COR-2).
 */
internal fun calendarHolder(
    session: AthleteSession,
    scope: CoroutineScope,
    suggestions: SuggestionsHolder,
    reloadBuilder: () -> Unit = {},
): CalendarHolder =
    CalendarHolder(
        session,
        scope,
        onDeleted = suggestions::markStale,
        onSpansChanged = {
            suggestions.markStale()
            reloadBuilder()
        },
        onMoved = suggestions::markStale,
    )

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
    val analysis = remember { AnalysisService(session) }
    val writer = remember { PlanWriter(session, VerificationRunner(session)) }
    val revisions = remember { RevisionService(session, writer) }
    val suggestions =
        remember {
            val accept = AcceptService(session, VerificationRunner(session))
            SuggestionsHolder(session, analysis, accept, sessionScope, ThresholdWriter(session), revisions).also { it.analyse() }
        }
    // A realigned plan, or a rejected Realign card, changes what the analysis finds; a realigned plan applied is the one
    // to analyse (COR-1).
    val realign =
        remember {
            RealignHolder(
                session,
                analysis,
                revisions,
                sessionScope,
                Dispatchers.Default,
                onChanged = { suggestions.analyse() },
                onApplied = suggestions::followApplied,
            )
        }
    val dashboard = remember { DashboardHolder(session, sessionScope, analysis) }
    val summaries = remember { AthleteSummariesHolder(session, sessionScope, suggestions.pendingWritable) }
    // A plan is written in the display unit (QA-6).
    val units = LocalUnits.current
    val generator =
        remember {
            GeneratorHolder(session, writer, sessionScope, Dispatchers.Default, suggestions::markStale, suggestions::followApplied)
                .also {
                    it.setUnits(units)
                    it.load()
                }
        }
    LaunchedEffect(generator, units) { generator.setUnits(units) }
    // A plan written, a move saved, a workout deleted or a sick, injured or holiday entry changed on another tab changes
    // what the analysis finds; a plan the builder applied is the one to analyse next, not the one it replaced (COR-1). A
    // sick, injured or holiday entry changed there is also time off the plan builder plans around (COR-2).
    val calendar = remember { calendarHolder(session, sessionScope, suggestions) { generator.load() } }
    val timeOff =
        remember {
            // The plan builder's inputs, the calendar and the analysis read time off and injuries, so each change reloads the
            // first two (the calendar its away periods; a span event write refreshes it whole) and stales the analysis.
            val onChanged = {
                generator.load()
                calendar.reloadAwayPeriods()
                suggestions.markStale()
            }
            TimeOffHolder(session, sessionScope, onChanged)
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
    CompositionLocalProvider(LocalShortcuts provides shortcuts, LocalTextFocus provides textFocus, LocalOpenDialogs provides dialogs) {
        Row(Modifier.fillMaxSize().then(keys)) {
            Sidebar(
                session,
                connect,
                summaries,
                tab,
                onTab,
                rail,
                suggestionCount,
                calendar.state
                    .collectAsState()
                    .value.lockHint,
            )
            VerticalDivider(color = MaterialTheme.colorScheme.outline)
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (tab) {
                    AppTab.DASHBOARD -> DashboardScreen(dashboard, suggestions, connect, onTab)
                    AppTab.CALENDAR -> CalendarScreen(calendar, athleteName) { onTab(AppTab.SETTINGS) }
                    AppTab.GENERATE -> GeneratorScreen(generator, connect, realign) { onTab(AppTab.CALENDAR) }
                    AppTab.SUGGESTIONS -> SuggestionsScreen(suggestions, realign, athleteName) { onTab(AppTab.CALENDAR) }
                    AppTab.SETTINGS -> SettingsScreen(connect, display, timeOff)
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
    val width: Dp = if (rail) RailWidth else SidebarWidth
    val status by session.client.status.collectAsState()
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .background(ext.sidebar)
            .padding(horizontal = if (rail) Spacing.m else Spacing.ml, vertical = Spacing.xl),
        horizontalAlignment = if (rail) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Box(Modifier.padding(start = if (rail) 0.dp else Spacing.ml, top = Spacing.xs, bottom = Spacing.xl)) { Brand(showName = !rail) }
        AthleteSwitcher(
            session,
            connect,
            summaries,
            onManage = { onTab(AppTab.SETTINGS) },
            rail = rail,
            locked = lockHint != null,
            lockedHint = lockHint ?: CalendarHolder.SAVING_MOVE,
        )
        Spacer(Modifier.height(Spacing.ml))
        AppTab.entries.filter { it != AppTab.SETTINGS }.forEach { entry ->
            NavItem(entry, tab == entry, rail, if (entry == AppTab.SUGGESTIONS) suggestionCount else 0) { onTab(entry) }
        }
        Spacer(Modifier.weight(1f))
        NavItem(AppTab.SETTINGS, tab == AppTab.SETTINGS, rail, 0) { onTab(AppTab.SETTINGS) }
        ConnectionFooter(status, rail)
    }
}

/** The sidebar footer's text for [status] (SPEC AC 125). */
internal fun connectionText(status: ConnectionStatus): String =
    when (status) {
        ConnectionStatus.UNKNOWN -> "Connecting to intervals.icu…"
        ConnectionStatus.CONNECTED -> "Connected to intervals.icu"
        ConnectionStatus.RECONNECTING -> "Reconnecting…"
        ConnectionStatus.OFFLINE -> "Offline"
    }

/** The footer dot's colour for [status], from the theme's [colors] (SPEC AC 125). */
internal fun connectionDotColor(
    status: ConnectionStatus,
    colors: ExtendedColors,
): Color =
    when (status) {
        ConnectionStatus.CONNECTED -> colors.success
        ConnectionStatus.RECONNECTING -> colors.attention
        ConnectionStatus.UNKNOWN, ConnectionStatus.OFFLINE -> colors.faint
    }

/**
 * Below a hairline, a dot in [status]'s colour and [connectionText]; in the [rail], the dot alone, with the text as its
 * tooltip (SPEC AC 125, 126).
 */
@Composable
internal fun ConnectionFooter(
    status: ConnectionStatus,
    rail: Boolean,
) {
    val text = connectionText(status)
    val color = connectionDotColor(status, ext)
    val dot: @Composable () -> Unit = { Box(Modifier.size(7.dp).clip(CircleShape).background(color)) }
    Hairline(Modifier.padding(top = Spacing.s), color = ext.hairline)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = if (rail) 0.dp else Spacing.ml, vertical = Spacing.ml),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(Spacing.ml),
    ) {
        if (rail) {
            WithTooltip(text, dot)
        } else {
            dot()
            Muted(text)
        }
    }
}

@Composable
private fun NavItem(
    entry: AppTab,
    selected: Boolean,
    rail: Boolean,
    count: Int,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background by animateColorAsState(
        when {
            selected -> colors.primaryContainer
            hovered -> colors.surfaceVariant
            else -> colors.surfaceVariant.copy(alpha = 0f)
        },
        Motion.short(),
    )
    val content = if (selected || hovered) colors.onSurface else colors.onSurfaceVariant
    val item: @Composable () -> Unit = {
        Row(
            Modifier
                .then(if (rail) Modifier.size(44.dp) else Modifier.fillMaxWidth().height(40.dp))
                .clip(MaterialTheme.shapes.small)
                .background(background)
                .clickable(interaction, null, role = Role.Tab, onClick = onClick)
                .semantics { this.selected = selected }
                .padding(horizontal = if (rail) 0.dp else Spacing.ml),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(Spacing.l),
        ) {
            Box {
                Icon(entry.icon, entry.title, Modifier.size(18.dp), tint = if (selected) colors.primary else content)
                if (rail && count > 0) {
                    Text(
                        "$count",
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(start = Spacing.xl)
                            .clip(CircleShape)
                            .background(colors.surfaceVariant)
                            .padding(horizontal = Spacing.xs),
                        style = MaterialTheme.typography.badge,
                    )
                }
            }
            if (!rail) {
                Text(
                    entry.title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (count > 0) {
                    Text(
                        "$count",
                        Modifier.clip(CircleShape).background(colors.surfaceVariant).padding(horizontal = Spacing.m, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
    if (rail) WithTooltip(entry.title, item) else item()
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

/** An athlete's line in the switcher menu: "You" for the owner, then this week's [summary] when it has been read. */
internal fun switcherLine(
    isOwner: Boolean,
    summary: AthleteSummary?,
): String =
    when {
        summary == null -> if (isOwner) "You" else "Coached"
        isOwner -> "You · ${summary.subtitle}"
        else -> summary.subtitle
    }

/**
 * The switcher button's line under the selected athlete's name, of [count] athletes in all (QA-29): the owner is "You",
 * with how many they coach ("You · coaching 2"); a coached athlete is "Coached by you", never a count that reads as theirs.
 */
internal fun athleteSubtitle(
    isOwner: Boolean,
    count: Int,
): String =
    when {
        !isOwner -> "Coached by you"
        count > 1 -> "You · coaching ${count - 1}"
        else -> "You"
    }
