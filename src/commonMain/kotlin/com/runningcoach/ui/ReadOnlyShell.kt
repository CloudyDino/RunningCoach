package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import com.runningcoach.app.AthleteReads
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Zone
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.datetime.YearMonth
import kotlinx.datetime.format
import kotlinx.datetime.minusMonth
import kotlinx.datetime.plusMonth
import kotlin.time.Clock

private const val DESKTOP_DOWNLOAD = "https://github.com/CloudyDino/RunningCoach/releases"

private enum class ReadOnlyTab(
    val label: String,
) {
    DASHBOARD("Dashboard"),
    CALENDAR("Calendar"),
    SETTINGS("Settings"),
}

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
    var tab by remember { mutableStateOf(ReadOnlyTab.DASHBOARD) }
    var units by remember { mutableStateOf(initialUnits ?: Units.MILES) }
    var unitsChosen by remember { mutableStateOf(initialUnits != null) }
    var unitsError by remember { mutableStateOf(initialUnitsError) }
    val athlete by reads.selectedAthleteId.collectAsState()
    val athletes by reads.athletes.collectAsState()
    val signInState by signIn.state.collectAsState()
    var month by remember(athlete) { mutableStateOf<YearMonth?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var name by remember(athlete) { mutableStateOf<String?>(null) }
    var dashboard by remember(athlete) { mutableStateOf<ReadOnlyDashboard?>(null) }
    var calendar by remember(athlete) { mutableStateOf<CalendarState?>(null) }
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
        if (tab == ReadOnlyTab.SETTINGS) return@LaunchedEffect
        loading = true
        if (tab == ReadOnlyTab.DASHBOARD) dashboard = null else calendar = null
        try {
            when (tab) {
                ReadOnlyTab.DASHBOARD ->
                    inSession(sessionScope) { views.dashboard(athlete) }.let {
                        name = it.athleteName
                        dashboard = it
                    }
                ReadOnlyTab.CALENDAR ->
                    inSession(sessionScope) { views.calendar(athlete, month) }.let { (n, state) ->
                        name = n
                        calendar = state
                    }
                ReadOnlyTab.SETTINGS -> Unit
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
                    Column(Modifier.fillMaxSize()) {
                        FlowRow(
                            Modifier.fillMaxWidth().padding(Spacing.l),
                            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                            verticalArrangement = Arrangement.spacedBy(Spacing.s),
                        ) {
                            Segmented(ReadOnlyTab.entries, tab, ReadOnlyTab::label, { tab = it })
                            if (athletes.size > 1) Segmented(athletes, athlete, signInState::nameOf, reads::select)
                        }
                        Hairline()
                        Muted(
                            "Editing your plan is coming soon; use the desktop app for now",
                            Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s),
                        )
                        if (tab == ReadOnlyTab.DASHBOARD && dashboard?.historyMissing == true) {
                            Muted(
                                "Some plan details are only available in the desktop app.",
                                Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s),
                            )
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when {
                                tab == ReadOnlyTab.SETTINGS ->
                                    Page("Settings", context = name) {
                                        signInState.error?.let { ErrorText(it) }
                                        unitsError?.let { ErrorText(it) }
                                        Text("Athletes", style = MaterialTheme.typography.titleMedium)
                                        athletes.forEach { id ->
                                            Row {
                                                Text(signInState.nameOf(id), Modifier.weight(1f))
                                                if (id != reads.ownerId) {
                                                    AppButton("Remove", { signIn.removeCoached(id) }, busy = signInState.athleteBusy)
                                                }
                                            }
                                        }
                                        Field(
                                            "Add athlete by id",
                                            signInState.addAthleteInput,
                                            { signIn.onAddAthleteInput(it) },
                                            error = signInState.lookupError ?: signInState.athleteError,
                                        )
                                        signInState.lookupLabel(athletes)?.let { Muted(it) }
                                        AppButton(
                                            "Add athlete",
                                            { signIn.addCoached() },
                                            enabled = signInState.canAddAthlete(athletes),
                                            busy = signInState.athleteBusy,
                                        )
                                        if (signIn.offersRemember) {
                                            Row(
                                                Modifier.toggleable(
                                                    signInState.rememberCredentials,
                                                    enabled = !signInState.loggingOut,
                                                    role = Role.Checkbox,
                                                    onValueChange = { signIn.setRememberCredentials(it) },
                                                ),
                                            ) {
                                                Checkbox(signInState.rememberCredentials, onCheckedChange = null)
                                                Text("Remember me on this device")
                                            }
                                        }
                                        Text("Distance units", style = MaterialTheme.typography.titleMedium)
                                        Segmented(Units.entries, units, { it.distanceLabel }, {
                                            try {
                                                saveUnits(it)
                                                units = it
                                                unitsChosen = true
                                                unitsError = null
                                            } catch (e: Exception) {
                                                unitsError = "Could not save distance units in this browser."
                                            }
                                        })
                                        AppButton(
                                            "Disconnect",
                                            { signIn.logout(clearLocalData = false) },
                                            busy = signInState.loggingOut,
                                        )
                                        if (confirmRemove) {
                                            Muted(
                                                "This removes athletes, plan history and unfinished-write recovery records from this browser.",
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                                                AppButton(
                                                    "Remove data and disconnect",
                                                    { signIn.logout(clearLocalData = true) },
                                                    busy = signInState.loggingOut,
                                                )
                                                AppButton("Cancel", { confirmRemove = false }, enabled = !signInState.loggingOut)
                                            }
                                        } else {
                                            AppButton("Remove all local data", { confirmRemove = true }, enabled = !signInState.loggingOut)
                                        }
                                    }
                                error != null ->
                                    Page("Unable to load", loading = loading, actions = {
                                        IconAction(AppIcons.Refresh, "Refresh", { refresh++ })
                                    }) { ErrorText(error.orEmpty()) }
                                tab == ReadOnlyTab.DASHBOARD && dashboard != null ->
                                    DashboardContent(
                                        dashboard!!.state,
                                        SuggestionsState(),
                                        name,
                                        { Clock.System.now() },
                                        { refresh++ },
                                        {},
                                        showSuggestions = false,
                                    )
                                tab == ReadOnlyTab.CALENDAR && calendar != null ->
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
