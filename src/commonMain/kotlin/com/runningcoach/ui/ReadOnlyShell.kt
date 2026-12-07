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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.dp
import com.runningcoach.app.AthleteReads
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.ExpandChevron
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.SelectButton
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.athleteColor
import com.runningcoach.ui.components.firstName
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.caption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.datetime.YearMonth
import kotlinx.datetime.format
import kotlinx.datetime.minusMonth
import kotlinx.datetime.plusMonth
import kotlin.time.Clock

private const val DESKTOP_DOWNLOAD = "https://github.com/CloudyDino/RunningCoach/releases"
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
) {
    var tab by remember { mutableStateOf(AppTab.DASHBOARD) }
    var units by remember { mutableStateOf(initialUnits ?: Units.MILES) }
    var unitsChosen by remember { mutableStateOf(initialUnits != null) }
    var unitsError by remember { mutableStateOf(initialUnitsError) }
    val athlete by reads.selectedAthleteId.collectAsState()
    val athletes by reads.athletes.collectAsState()
    val status by reads.status.collectAsState()
    val signInState by signIn.state.collectAsState()
    var month by remember(athlete) { mutableStateOf<YearMonth?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var name by remember(athlete) { mutableStateOf<String?>(null) }
    var dashboard by remember(athlete, refresh) { mutableStateOf<ReadOnlyDashboard?>(null) }
    var calendar by remember(athlete, month, refresh) { mutableStateOf<CalendarState?>(null) }
    var error by remember(athlete) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current

    fun report(error: IntervalsApiException): String {
        println("Read failed: IntervalsApiException HTTP ${error.status ?: "network"}")
        if (!signInState.oauth && error.status in listOf(401, 403)) {
            return "intervals.icu refused the API key (HTTP ${error.status}). Disconnect in Settings and connect again with a current key."
        }
        return readLoadErrorText(error, signInState.oauth, reads.athleteIds.drop(1), signInState::nameOf)
            .replace("Settings → Account", "Settings")
    }
    val views =
        remember(reads, preferences, signInState.oauth, signInState.athleteNames) {
            ReadOnlyViews(reads, preferences, { Clock.System.now() }, ::report)
        }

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

    LaunchedEffect(reads, athlete, tab, month, refresh) {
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
                    inSession(sessionScope) { views.calendar(athlete, month) }.let { (n, state) ->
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

    RunningCoachTheme(ThemeMode.SYSTEM) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalWindowWidth provides maxWidth, LocalUnits provides units) {
                    val rail = maxWidth < Breakpoints.Expanded
                    Row(Modifier.fillMaxSize()) {
                        AppSidebar(tab, { tab = it }, rail, 0, status) {
                            ReadOnlyAthleteSwitcher(reads, athletes, athlete, signInState::nameOf, rail) {
                                tab = AppTab.SETTINGS
                            }
                        }
                        VerticalDivider(color = MaterialTheme.colorScheme.outline)
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Muted(
                                "Editing your plan is coming soon; use the desktop app for now",
                                Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s),
                            )
                            if (tab == AppTab.DASHBOARD && dashboard?.historyMissing == true) {
                                Muted(
                                    "Some plan details are only available in the desktop app.",
                                    Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s),
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                when {
                                    tab == AppTab.SETTINGS ->
                                        ReadOnlySettings(
                                            signIn,
                                            signInState,
                                            reads,
                                            athletes,
                                            units,
                                            unitsError,
                                            confirmRemove,
                                            { confirmRemove = it },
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
                                        )
                                    tab == AppTab.GENERATE || tab == AppTab.SUGGESTIONS ->
                                        Page(tab.title, context = name) {
                                            Muted("Coming soon to the web; use the desktop app.")
                                            AppButton("Download desktop app", { uri.openUri(DESKTOP_DOWNLOAD) })
                                        }
                                    error != null ->
                                        Page("Unable to load", loading = loading, actions = {
                                            IconAction(AppIcons.Refresh, "Refresh", { refresh++ })
                                        }) { ErrorText(error.orEmpty()) }
                                    tab == AppTab.DASHBOARD && dashboard != null ->
                                        DashboardContent(
                                            dashboard!!.state,
                                            SuggestionsState(),
                                            name,
                                            { Clock.System.now() },
                                            { refresh++ },
                                            {},
                                            showSuggestions = false,
                                        )
                                    tab == AppTab.CALENDAR && calendar != null ->
                                        ReadOnlyCalendar(calendar!!, name, { month = it }, { refresh++ })
                                    else -> Page("Loading", loading = true) {}
                                }
                            }
                            Hairline()
                            FlowRow(
                                Modifier.fillMaxWidth().padding(horizontal = Spacing.l, vertical = Spacing.xs),
                                horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                            ) {
                                AppButton("Download desktop app", { uri.openUri(DESKTOP_DOWNLOAD) }, kind = ButtonKind.GHOST)
                                AppButton("Privacy", { uri.openUri("privacy.html") }, kind = ButtonKind.GHOST)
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
    onManage: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val index = athletes.indexOf(athlete).coerceAtLeast(0)
    Box {
        if (rail) {
            Column(
                Modifier
                    .width(AthleteRailWidth)
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.surface)
                    .border(AthleteBorderWidth, if (expanded) colors.primary else colors.outline, MaterialTheme.shapes.medium)
                    .clickable(role = Role.Button, onClickLabel = "Switch athlete") { expanded = true }
                    .padding(horizontal = Spacing.xs, vertical = Spacing.s),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Avatar(nameOf(athlete), athleteColor(index))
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
                { expanded = true },
                expanded = expanded,
                fillWidth = true,
                leading = { Avatar(nameOf(athlete), athleteColor(index)) },
                subtitle = athleteSubtitle(athlete == reads.ownerId, athletes.size),
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(horizontal = Spacing.ml, vertical = Spacing.ml),
            )
        }
        AppMenu(expanded, { expanded = false }, offset = DpOffset(MenuOffsetX, Spacing.s), header = "Athletes") {
            athletes.forEachIndexed { i, id ->
                MenuRow(
                    nameOf(id),
                    { reads.select(id) },
                    selected = id == athlete,
                    subtitle = switcherLine(id == reads.ownerId, null),
                    leading = { Avatar(nameOf(id), athleteColor(i), size = AthleteMenuAvatarSize) },
                )
            }
            MenuDivider()
            MenuAction("Manage athletes…", onManage)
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
    confirmRemove: Boolean,
    onConfirmRemove: (Boolean) -> Unit,
    onUnits: (Units) -> Unit,
) {
    val stacked = LocalWindowWidth.current < Breakpoints.Expanded
    Page("Settings") {
        Section("Account", "Your connected intervals.icu account.", stacked) {
            state.error?.let { ErrorText(it) }
            Text(state.nameOf(reads.ownerId), style = MaterialTheme.typography.bodyMedium)
            if (signIn.offersRemember) {
                RememberChoice(state.rememberCredentials, enabled = !state.loggingOut, onChange = signIn::setRememberCredentials)
            }
            AppButton("Disconnect", { signIn.logout(clearLocalData = false) }, busy = state.loggingOut)
            if (confirmRemove) {
                Muted("This removes athletes, plan history and unfinished-write recovery records from this browser.")
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    AppButton("Remove data and disconnect", { signIn.logout(clearLocalData = true) }, busy = state.loggingOut)
                    AppButton("Cancel", { onConfirmRemove(false) }, enabled = !state.loggingOut)
                }
            } else {
                AppButton("Remove all local data", { onConfirmRemove(true) }, enabled = !state.loggingOut)
            }
        }
        Hairline()
        Section(
            "Athletes",
            "Athletes you coach. Your connection must be able to read each one; RunningCoach checks when you add them.",
            stacked,
        ) {
            Column {
                athletes.forEachIndexed { i, id ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
                    ) {
                        Avatar(state.nameOf(id), athleteColor(i))
                        Text(state.nameOf(id), Modifier.weight(1f))
                        if (id == reads.ownerId) {
                            Tag("You")
                        } else {
                            AppButton("Remove", { signIn.removeCoached(id) }, kind = ButtonKind.GHOST, busy = state.athleteBusy)
                        }
                    }
                    Hairline()
                }
            }
            Field(
                "Add athlete by id",
                state.addAthleteInput,
                signIn::onAddAthleteInput,
                error = state.lookupError ?: state.athleteError,
            )
            state.lookupLabel(athletes)?.let { Muted(it) }
            AppButton("Add athlete", { signIn.addCoached() }, enabled = state.canAddAthlete(athletes), busy = state.athleteBusy)
        }
        Hairline()
        Section("Time off and injuries", "Time off from intervals.icu and this app.", stacked) {
            Muted("Coming soon to the web; use the desktop app.")
        }
        Hairline()
        Section("Display", null, stacked) {
            unitsError?.let { ErrorText(it) }
            Text("Distance units", style = MaterialTheme.typography.labelMedium)
            Segmented(Units.entries, units, { it.distanceLabel }, onUnits)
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

@Composable
private fun ReadOnlyCalendar(
    state: CalendarState,
    name: String?,
    onMonth: (YearMonth) -> Unit,
    onRefresh: () -> Unit,
) {
    var selection by remember(state.month) { mutableStateOf<CalendarSelection?>(null) }
    val month = state.month ?: return
    val width = LocalWindowWidth.current
    Page(
        month.format(Dates.monthYear),
        context = name,
        actions = {
            IconAction(AppIcons.ChevronLeft, "Previous month", { onMonth(month.minusMonth()) })
            IconAction(AppIcons.ChevronRight, "Next month", { onMonth(month.plusMonth()) })
            IconAction(AppIcons.Refresh, "Refresh", onRefresh)
        },
    ) {
        if (state.awayUnreadable) Muted("Some plan details are only available in the desktop app.")
        state.error?.let { ErrorText(it) }
        val strides = state.weeks.any { w -> w.days.any { d -> d.entries.any { it.zone == Zone.STRIDE } } }
        Legend(width >= Breakpoints.Medium, strides)
        MonthGridView(
            state.weeks,
            selection,
            strips = width < Breakpoints.Expanded,
            Modifier.fillMaxWidth(),
            { selection = it },
            { false },
            emptyList(),
            null,
            DayGestures({}, {}, {}, {}),
        ) { _, _ -> }
        when (val selected = selection) {
            is CalendarSelection.Entry ->
                Panel(Modifier.fillMaxWidth()) {
                    Text(selected.entry.title, style = MaterialTheme.typography.titleMedium)
                    Muted(selected.entry.date.format(Dates.weekdayDayMonth))
                    val description = selected.entry.workout?.description ?: selected.entry.event?.description
                    description?.takeIf { it.isNotBlank() }?.let { Text(it.trim()) }
                    selected.entry.activity
                        ?.distanceM
                        ?.let { Muted("Distance: ${LocalUnits.current.distanceWithUnit(it)}") }
                }
            is CalendarSelection.Span -> Text("${selected.entry.title}: ${selected.entry.dates}")
            null -> Muted("Select a workout or span to see its date.")
        }
    }
}
