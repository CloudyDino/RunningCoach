package com.runningcoach.web.preview

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import com.runningcoach.domain.Availability
import com.runningcoach.domain.SpanKind
import com.runningcoach.domain.Zone
import com.runningcoach.ui.AppTab
import com.runningcoach.ui.Breakpoints
import com.runningcoach.ui.FormErrors
import com.runningcoach.ui.LocalShortcuts
import com.runningcoach.ui.LocalWindowSize
import com.runningcoach.ui.LocalWindowWidth
import com.runningcoach.ui.Page
import com.runningcoach.ui.Shortcut
import com.runningcoach.ui.ShortcutList
import com.runningcoach.ui.ShortcutState
import com.runningcoach.ui.commandKey
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.AppMenu
import com.runningcoach.ui.components.Avatar
import com.runningcoach.ui.components.BarChart
import com.runningcoach.ui.components.BarKind
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.CellKind
import com.runningcoach.ui.components.ChartBar
import com.runningcoach.ui.components.ChipLook
import com.runningcoach.ui.components.ChipSpec
import com.runningcoach.ui.components.ConfirmDialog
import com.runningcoach.ui.components.DataTable
import com.runningcoach.ui.components.Field
import com.runningcoach.ui.components.FilterPill
import com.runningcoach.ui.components.GroupCard
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Kbd
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.LegendMark
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.OptionCard
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Panes
import com.runningcoach.ui.components.PhaseRibbon
import com.runningcoach.ui.components.RangeBar
import com.runningcoach.ui.components.Receipt
import com.runningcoach.ui.components.RibbonLabel
import com.runningcoach.ui.components.Segmented
import com.runningcoach.ui.components.SelectButton
import com.runningcoach.ui.components.SpanBar
import com.runningcoach.ui.components.Sparkline
import com.runningcoach.ui.components.TableColumn
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.components.ThinBar
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.components.WithTooltip
import com.runningcoach.ui.components.WorkoutChange
import com.runningcoach.ui.components.WorkoutChip
import com.runningcoach.ui.components.WorkoutProfile
import com.runningcoach.ui.components.ZoneDot
import com.runningcoach.ui.displayName
import com.runningcoach.ui.label
import com.runningcoach.ui.shortcutFor
import com.runningcoach.ui.span
import com.runningcoach.ui.theme.RunningCoachTheme
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.ThemeMode
import com.runningcoach.ui.theme.ext
import com.runningcoach.ui.theme.preloadBundledFonts
import com.runningcoach.ui.toPress
import com.runningcoach.ui.zone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/** The element `preview.html` gives the preview to draw in. */
private const val PREVIEW_CONTAINER_ID = "preview"

/** Draws the [UiPreview] once the bundled fonts have loaded, or says in the page why it cannot. */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    MainScope().launch {
        val fonts = runCatching { preloadBundledFonts() }
        fonts.exceptionOrNull()?.let { error ->
            if (error is CancellationException) throw error
            setContainerText(PREVIEW_CONTAINER_ID, "Could not load the bundled fonts: ${error.message ?: error}")
            return@launch
        }
        ComposeViewport(PREVIEW_CONTAINER_ID) { UiPreview() }
    }
}

/** Puts [text] in the page element [id], such as the preview's container when it cannot draw. */
private fun setContainerText(
    id: String,
    text: String,
): Unit = js("document.getElementById(id).textContent = text")

/**
 * A development-only gallery of the shared theme, components and page layout, filled with synthetic data, for checking
 * how they look in a browser beside the desktop app. Nothing here reads or writes intervals.icu or browser storage.
 */
@Composable
fun UiPreview() {
    var mode by remember { mutableStateOf(ThemeMode.DARK) }
    val shortcuts = remember { ShortcutState() }
    RunningCoachTheme(mode) {
        // As in the desktop shell, a background Surface gives every page's text its content colour.
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // The browser has no window-level key hook, so a focused root receives the keys bubbling up from the page.
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .onPreviewKeyEvent { it.type == KeyEventType.KeyDown && toggleHelp(it, shortcuts) }
                    .focusRequester(focus)
                    .focusable(),
            ) {
                CompositionLocalProvider(
                    LocalWindowWidth provides maxWidth,
                    LocalWindowSize provides DpSize(maxWidth, maxHeight),
                    LocalShortcuts provides shortcuts,
                ) {
                    var screen by remember { mutableStateOf(PreviewScreen.COMPONENTS) }
                    Column(Modifier.fillMaxSize()) {
                        PreviewBar(screen, { screen = it }, mode) { mode = it }
                        Box(Modifier.weight(1f)) {
                            when (screen) {
                                PreviewScreen.COMPONENTS -> PreviewPage()
                                PreviewScreen.DASHBOARD -> DashboardPreview()
                                PreviewScreen.CALENDAR -> CalendarPreview()
                                PreviewScreen.PLAN -> PlanPreviewScreen()
                                PreviewScreen.SUGGESTIONS -> SuggestionsPreview()
                            }
                        }
                    }
                    if (shortcuts.helpOpen) {
                        ShortcutList(Modifier.align(Alignment.TopEnd).padding(Spacing.xxl)) { shortcuts.helpOpen = false }
                    }
                }
            }
        }
    }
}

/** Which shared screen shows, and the theme, above every preview page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreviewBar(
    screen: PreviewScreen,
    onScreen: (PreviewScreen) -> Unit,
    mode: ThemeMode,
    onMode: (ThemeMode) -> Unit,
) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.xxl, vertical = Spacing.m),
        horizontalArrangement = Arrangement.spacedBy(Spacing.l),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Segmented(PreviewScreen.entries, screen, PreviewScreen::label, onScreen)
        Segmented(listOf(ThemeMode.LIGHT, ThemeMode.DARK), mode, { if (it == ThemeMode.LIGHT) "Light" else "Dark" }, onMode)
        Muted("Development only · synthetic data")
    }
    Hairline()
}

@Composable
private fun PreviewPage() =
    Page(
        title = "UI preview",
        context = "Synthetic sample data",
        contextDetail = "Development only",
    ) {
        Notice(
            "Shared code rendered in the browser. Screens whose holders still need desktop-only services show their shared parts in the other tabs.",
            tone = Tone.PRIMARY,
        )
        val stack = LocalWindowWidth.current < Breakpoints.Medium
        Panes(stack = stack, weights = listOf(1f, 1f)) { index, modifier -> if (index == 0) Actions(modifier) else Labels(modifier) }
        Charts()
        Panes(stack = stack, weights = listOf(1f, 1f)) { index, modifier -> if (index == 0) Workouts(modifier) else Form(modifier) }
        Table()
    }

/** ⌘/ (Ctrl+/ outside macOS) toggles the shortcut list and Esc closes it, as in the desktop shell. */
private fun toggleHelp(
    event: KeyEvent,
    shortcuts: ShortcutState,
): Boolean =
    when (shortcutFor(event.toPress(), AppTab.DASHBOARD, textFocused = false, helpOpen = shortcuts.helpOpen)) {
        Shortcut.ToggleHelp -> true.also { shortcuts.helpOpen = !shortcuts.helpOpen }
        Shortcut.Close -> true.also { shortcuts.helpOpen = false }
        else -> false
    }

@Composable
private fun Section(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) = Panel(modifier.fillMaxWidth()) {
    PanelHeader(title)
    content()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(modifier: Modifier) =
    Section("Buttons and menus", modifier) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            ButtonKind.entries.forEach { kind -> AppButton(kind.name.lowercase().replace('_', ' '), {}, kind = kind) }
            AppButton("Busy", {}, kind = ButtonKind.PRIMARY, busy = true)
            AppButton("Disabled", {}, enabled = false)
            AppButton("Refresh", {}, icon = AppIcons.Refresh)
            IconAction(AppIcons.Settings, "Settings", {})
            WithTooltip("A tooltip from the shared bubble") { Tag("Hover me", icon = AppIcons.Info) }
        }
        var open by remember { mutableStateOf(false) }
        var athlete by remember { mutableStateOf(SAMPLE_ATHLETES.first()) }
        Box {
            SelectButton(
                athlete,
                { open = true },
                expanded = open,
                leading = { Avatar(athlete, ext.data2) },
                subtitle = "Coached athlete",
            )
            AppMenu(open, { open = false }, header = "Athletes") {
                SAMPLE_ATHLETES.forEach { name ->
                    MenuRow(name, { athlete = name }, selected = name == athlete, leading = { Avatar(name, ext.data1) })
                }
                MenuDivider()
                MenuAction("Manage athletes…") {}
            }
        }
        var confirm by remember { mutableStateOf(false) }
        AppButton("Open a confirm dialog", { confirm = true }, kind = ButtonKind.GHOST)
        if (confirm) {
            ConfirmDialog(
                "Delete 3 workouts?",
                "Synthetic workouts only; nothing is written.",
                "Delete",
                { confirm = false },
                { confirm = false },
                confirmKind = ButtonKind.DANGER_FILLED,
            )
        }
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Labels(modifier: Modifier) =
    Section("Tags, notices and keys", modifier) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Tone.entries.forEach { Tag(it.name.lowercase(), tone = it) }
            Tag("Warning on neutral", icon = AppIcons.Info, iconTone = Tone.ATTENTION)
        }
        Notice("Your plan's long run grows 12% this week.", tone = Tone.ATTENTION)
        Notice("Couldn't reach intervals.icu.", tone = Tone.DANGER)
        Receipt("Plan written", "18 workouts on the calendar, read back and checked.")
        var filter by remember { mutableStateOf("Volume") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            listOf("Volume" to 9, "Intensity" to 3, "Recovery" to 0).forEach { (name, count) ->
                FilterPill(name, count, filter == name) { filter = name }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            Kbd(commandKey())
            Kbd("/")
            Muted("toggles the shortcut list")
        }
    }

@Composable
private fun Charts() =
    Section("Charts and strips") {
        val bars =
            SAMPLE_WEEKS.mapIndexed { i, km ->
                ChartBar(
                    label = "W${i + 1}",
                    value = km,
                    kind =
                        if (i < NOW_WEEK) {
                            BarKind.PAST
                        } else if (i == NOW_WEEK) {
                            BarKind.NOW
                        } else {
                            BarKind.PLANNED
                        },
                    target = if (i >= NOW_WEEK) km + 4 else null,
                )
            }
        var selected by remember { mutableStateOf<Int?>(NOW_WEEK) }
        BarChart(bars, { "${it.toInt()} km" }, ceiling = 70.0, ceilingLabel = "Safe ceiling", selected = selected, onBarClick = {
            selected =
                it
        })
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xxl)) {
            MiniFigure("Fitness", "54", "CTL")
            MiniFigure("Form", "-12", "TSB")
            MiniFigure("This week", "48.2", "km")
        }
        Sparkline(SAMPLE_WEEKS, ext.data1)
        PhaseRibbon(
            listOf(ext.zoneE, ext.zoneE, ext.zoneE, ext.zoneM, ext.zoneM, ext.zoneT, ext.zoneT, ext.zoneI, ext.zoneR, ext.race),
            marker = NOW_WEEK,
            markerLabel = "Now",
            labels = listOf(RibbonLabel("Base", 0, 3), RibbonLabel("Build", 3, 4), RibbonLabel("Peak", 7, 2), RibbonLabel("Race", 9, 1)),
        )
        RangeBar(0.3f, 0.7f, 0.55f, ext.success.copy(alpha = 0.3f), MaterialTheme.colorScheme.onSurface)
        ThinBar(0.62f, ext.data2)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            LegendMark.entries.forEach { LegendItem(it.name.lowercase().replace('_', ' '), ext.data1, it) }
        }
    }

@Composable
private fun Workouts(modifier: Modifier) =
    Section("Workouts and spans", modifier) {
        WorkoutProfile(
            listOf(
                Zone.E to 15.0,
                Zone.T to 5.0,
                Zone.REST to 2.0,
                Zone.T to 5.0,
                Zone.REST to 2.0,
                Zone.T to 5.0,
                Zone.E to 10.0,
            ),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m), verticalAlignment = Alignment.CenterVertically) {
            Zone.entries.forEach { zone ->
                ZoneDot(ext.zone(zone))
                Text(zone.displayName, style = MaterialTheme.typography.bodySmall)
            }
        }
        ChipLook.entries.forEach { look ->
            WorkoutChip("Threshold 3 × 10 min", "11.2 km", ext.zoneT, look, offTarget = if (look == ChipLook.MISSED) "Skipped" else null)
        }
        WorkoutChange(
            removed = listOf(ChipSpec("Intervals 6 × 800 m", ext.zoneI)),
            added = listOf(ChipSpec("Easy 40 min", ext.zoneE), ChipSpec("Strides", ext.zoneStride)),
        )
        SpanKind.entries.forEach { kind ->
            Column(Modifier.width(SPAN_WIDTH)) {
                SpanBar(
                    "${kind.displayName} · ${Availability.LIMITED.label(LIMITED_CAP_SEC)}",
                    ext.span(kind),
                    starts = true,
                    ends = true,
                    hatched = kind == SpanKind.AWAY,
                )
            }
        }
        SpanBar("Normal span", ext.spanHoliday, starts = true, ends = false, light = true)
    }

private val SPAN_WIDTH = 320.dp
private const val LIMITED_CAP_SEC = 45 * 60

@Composable
private fun Form(modifier: Modifier) =
    Section("Form fields", modifier) {
        var name by remember { mutableStateOf("") }
        var goal by remember { mutableStateOf("3:1") }
        var errors by remember { mutableStateOf(FormErrors()) }
        val shown =
            errors.shown(
                buildMap {
                    if (name.isBlank()) put("name", "Give the plan a name.")
                    if (!GOAL_TIME.matches(goal)) put("goal", "Enter a time such as 3:10:00.")
                },
            )
        Field(
            "Plan name",
            name,
            { name = it },
            placeholder = "Spring marathon",
            error = shown["name"],
            onBlur = { errors = errors.leave("name") },
        )
        Field("Goal time", goal, { goal = it }, help = "h:mm:ss", error = shown["goal"], onBlur = { errors = errors.leave("goal") })
        var method by remember { mutableStateOf("Daniels") }
        SAMPLE_METHODS.forEach { (title, detail) -> OptionCard(title, method == title, { method = title }, detail = detail) }
        AppButton("Create", { errors = errors.submit() }, kind = ButtonKind.PRIMARY)
        GroupCard("Away periods", count = 2, note = "Synthetic holidays") {
            SAMPLE_AWAY.forEachIndexed { i, away ->
                if (i > 0) Hairline()
                Muted(away, Modifier.padding(horizontal = Spacing.section, vertical = Spacing.l))
            }
        }
    }

private val SAMPLE_METHODS = listOf("Daniels" to "Quality sessions by VDOT paces", "Singles" to "One quality run a day, sub-threshold")
private val SAMPLE_AWAY = listOf("12–19 Apr · Holiday", "3–5 May · Conference")
private val GOAL_TIME = Regex("""\d+:\d{2}:\d{2}""")

@Composable
private fun Table() =
    Section("Table") {
        DataTable(
            columns =
                listOf(
                    TableColumn("Date", CellKind.LABEL),
                    TableColumn("Workout", weight = 1f),
                    TableColumn("Distance", CellKind.NUMERIC),
                    TableColumn("Status", CellKind.TAG),
                ),
            rows =
                listOf(
                    listOf("Mon 6 Apr", "Easy 40 min", "7.5 km", "Done"),
                    listOf("Wed 8 Apr", "Threshold 3 × 10 min", "11.2 km", "Done"),
                    listOf("Fri 10 Apr", "Easy 30 min + strides", "6.0 km", ""),
                    listOf("Sun 12 Apr", "Long run", "24.0 km", "Planned"),
                ),
        )
    }

private const val NOW_WEEK = 6
private val SAMPLE_WEEKS = listOf(32.0, 35.0, 38.0, 30.0, 41.0, 44.0, 48.2, 52.0, 46.0, 38.0)
private val SAMPLE_ATHLETES = listOf("Alex Runner", "Sam Strider", "Jo Pacer")
