package com.runningcoach.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppServices
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.VerificationRunner
import com.runningcoach.data.AppInfo
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.ext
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

/** Window widths at which the layout changes; see the design spec. */
object Breakpoints {
    /** Below this the sidebar becomes an icon rail and two-column pages stack. */
    val Rail = 1000.dp

    /** Below this the calendar's workout detail overlays the grid instead of docking beside it. */
    val DockedDrawer = 1180.dp

    /** Below this the calendar drops its week column for a strip above each week. */
    val CalendarStrips = 900.dp

    /** Below this calendar chips show their title only. */
    val CompactChips = 640.dp
}

/** The window's current width, for layout decisions below the shell. */
val LocalWindowWidth = compositionLocalOf { 1280.dp }

private val SidebarWidth = 236.dp
private val RailWidth = 64.dp

/**
 * The root composable: a neutral launch screen while the stored connection is checked, then Connect or the app shell
 * opened on [initialTab].
 */
@Composable
fun App(
    services: AppServices,
    initialTab: AppTab = AppTab.DASHBOARD,
) {
    val scope = rememberCoroutineScope()
    val connect = remember { ConnectHolder(services, scope).also { it.restore() } }
    val display = remember { DisplayHolder(services, scope).also { it.load() } }
    val connectState by connect.state.collectAsState()
    val displayState by display.state.collectAsState()
    RunningCoachTheme(displayState.theme) {
        CompositionLocalProvider(LocalUnits provides displayState.units) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalWindowWidth provides maxWidth) {
                        val session = connectState.session
                        when {
                            session != null -> key(session) { Shell(session, connect, display, initialTab) }
                            connectState.starting -> LaunchScreen()
                            else -> ConnectScreen(connect)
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
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Brand(fontSize = 18)
            LinearProgressIndicator(
                Modifier.width(160.dp).height(2.dp).clip(CircleShape),
                color = ext.data2,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Muted("Opening your account…")
        }
    }
}

/** The brand mark: a dot in the intervals.icu red and the app name. */
@Composable
fun Brand(
    showName: Boolean = true,
    fontSize: Int = 15,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(ext.brand))
        if (showName) {
            Text(
                AppInfo.NAME,
                style = MaterialTheme.typography.titleSmall.copy(fontSize = fontSize.sp, fontWeight = FontWeight.Bold),
            )
        }
    }
}

/**
 * The connected app: sidebar (or rail) and the selected page. A new session gets fresh holders on the session's own
 * scope, which logging out cancels, and waits for, before it closes the session's client.
 */
@Composable
private fun Shell(
    session: AthleteSession,
    connect: ConnectHolder,
    display: DisplayHolder,
    initialTab: AppTab,
) {
    val sessionScope = remember { connect.sessionScope(session) }
    val dashboard = remember { DashboardHolder(session, sessionScope) }
    val calendar = remember { CalendarHolder(session, sessionScope) }
    val generator =
        remember {
            val writer = PlanWriter(session, VerificationRunner(session))
            GeneratorHolder(session, writer, sessionScope, Dispatchers.Default).also { it.load() }
        }
    val suggestions =
        remember {
            val accept = AcceptService(session, VerificationRunner(session))
            SuggestionsHolder(session, AnalysisService(session), accept, sessionScope).also { it.analyse() }
        }
    LaunchedEffect(session) { connect.refreshNames() }
    var tab by remember { mutableStateOf(initialTab) }
    val rail = LocalWindowWidth.current < Breakpoints.Rail
    val suggestionCount =
        suggestions.state
            .collectAsState()
            .value.context
            ?.suggestions
            ?.size ?: 0
    Row(Modifier.fillMaxSize()) {
        Sidebar(session, connect, tab, { tab = it }, rail, suggestionCount)
        VerticalDivider(color = MaterialTheme.colorScheme.outline)
        Box(Modifier.weight(1f).fillMaxHeight()) {
            when (tab) {
                AppTab.DASHBOARD -> DashboardScreen(dashboard, suggestions, connect) { tab = it }
                AppTab.CALENDAR -> CalendarScreen(calendar)
                AppTab.GENERATE -> GeneratorScreen(generator, connect)
                AppTab.SUGGESTIONS -> SuggestionsScreen(suggestions)
                AppTab.SETTINGS -> SettingsScreen(connect, display)
            }
        }
    }
}

@Composable
private fun Sidebar(
    session: AthleteSession,
    connect: ConnectHolder,
    tab: AppTab,
    onTab: (AppTab) -> Unit,
    rail: Boolean,
    suggestionCount: Int,
) {
    val width: Dp = if (rail) RailWidth else SidebarWidth
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .background(ext.sidebar)
            .padding(horizontal = if (rail) 8.dp else 10.dp, vertical = 14.dp),
        horizontalAlignment = if (rail) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.padding(start = if (rail) 0.dp else 10.dp, top = 4.dp, bottom = 14.dp)) { Brand(showName = !rail) }
        AthleteSwitcher(session, connect, onManage = { onTab(AppTab.SETTINGS) }, rail = rail)
        Spacer(Modifier.height(10.dp))
        AppTab.entries.filter { it != AppTab.SETTINGS }.forEach { entry ->
            NavItem(entry, tab == entry, rail, if (entry == AppTab.SUGGESTIONS) suggestionCount else 0) { onTab(entry) }
        }
        Spacer(Modifier.weight(1f))
        NavItem(AppTab.SETTINGS, tab == AppTab.SETTINGS, rail, 0) { onTab(AppTab.SETTINGS) }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp).padding(horizontal = if (rail) 0.dp else 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(10.dp),
        ) {
            WithTooltip("Connected to intervals.icu") { Box(Modifier.size(7.dp).clip(CircleShape).background(ext.success)) }
            if (!rail) Muted("Connected to intervals.icu")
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
        tween(150),
    )
    val content = if (selected || hovered) colors.onSurface else colors.onSurfaceVariant
    val item: @Composable () -> Unit = {
        Row(
            Modifier
                .then(if (rail) Modifier.size(44.dp) else Modifier.fillMaxWidth().height(40.dp))
                .clip(MaterialTheme.shapes.small)
                .background(background)
                .clickable(interaction, null, onClick = onClick)
                .padding(horizontal = if (rail) 0.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(11.dp),
        ) {
            Box {
                Icon(entry.icon, entry.title, Modifier.size(18.dp), tint = if (selected) colors.primary else content)
                if (rail && count > 0) {
                    Text(
                        "$count",
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(start = 14.dp)
                            .clip(CircleShape)
                            .background(colors.surfaceVariant)
                            .padding(horizontal = 4.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    )
                }
            }
            if (!rail) {
                Text(
                    entry.title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                    color = content,
                )
                if (count > 0) {
                    Text(
                        "$count",
                        Modifier.clip(CircleShape).background(colors.surfaceVariant).padding(horizontal = 7.dp, vertical = 1.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
    if (rail) WithTooltip(entry.title, item) else item()
}

/** The selected athlete by name with a chevron; opens a menu of every athlete and a link to manage them (AC 76). */
@Composable
fun AthleteSwitcher(
    session: AthleteSession,
    connect: ConnectHolder,
    onManage: () -> Unit,
    rail: Boolean,
) {
    val ids by session.athletes.collectAsState()
    val selected by session.selectedAthleteId.collectAsState()
    val names = connect.state.collectAsState().value
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val index = ids.indexOf(selected).coerceAtLeast(0)
    Box {
        Row(
            Modifier
                .then(if (rail) Modifier.width(48.dp) else Modifier.fillMaxWidth())
                .clip(MaterialTheme.shapes.medium)
                .background(colors.surface)
                .border(1.dp, if (expanded) colors.primary else colors.outline, MaterialTheme.shapes.medium)
                .clickable { expanded = true }
                .padding(horizontal = if (rail) 4.dp else 10.dp, vertical = if (rail) 6.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (rail) Arrangement.Center else Arrangement.spacedBy(10.dp),
        ) {
            if (rail) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Avatar(names.nameOf(selected), athleteColor(index))
                    Icon(AppIcons.ChevronDown, "Switch athlete", Modifier.size(12.dp), tint = colors.onSurfaceVariant)
                }
            } else {
                Avatar(names.nameOf(selected), athleteColor(index))
                Column(Modifier.weight(1f)) {
                    Text(
                        names.nameOf(selected),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Muted(athleteSubtitle(selected == session.ownerId, ids.size))
                }
                Icon(AppIcons.ChevronDown, "Switch athlete", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            offset = DpOffset(0.dp, 6.dp),
            shape = MaterialTheme.shapes.medium,
        ) {
            Text(
                "ATHLETES",
                Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            ids.forEachIndexed { i, id ->
                DropdownMenuItem(
                    leadingIcon = { Avatar(names.nameOf(id), athleteColor(i), size = 24.dp) },
                    text = {
                        Column {
                            Text(names.nameOf(id), style = MaterialTheme.typography.bodyMedium)
                            Muted(if (id == session.ownerId) "You" else "Coached")
                        }
                    },
                    trailingIcon =
                        if (id ==
                            selected
                        ) {
                            ({ Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = colors.primary) })
                        } else {
                            null
                        },
                    onClick = {
                        expanded = false
                        session.select(id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("Manage athletes…", style = MaterialTheme.typography.bodyMedium, color = colors.primary) },
                onClick = {
                    expanded = false
                    onManage()
                },
            )
        }
    }
}

private fun athleteSubtitle(
    isOwner: Boolean,
    count: Int,
): String {
    val who = if (isOwner) "You" else "Coached"
    return if (count > 1) "$who · $count athletes" else who
}
