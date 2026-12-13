package com.runningcoach.web.preview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.formatDisplayDate
import com.runningcoach.ui.AppTab
import com.runningcoach.ui.Breakpoints
import com.runningcoach.ui.CalendarSelection
import com.runningcoach.ui.ChecksCard
import com.runningcoach.ui.DashboardContent
import com.runningcoach.ui.DateRangeField
import com.runningcoach.ui.Dates
import com.runningcoach.ui.DayGestures
import com.runningcoach.ui.DayToggle
import com.runningcoach.ui.DiffView
import com.runningcoach.ui.Legend
import com.runningcoach.ui.LocalUnits
import com.runningcoach.ui.LocalWindowWidth
import com.runningcoach.ui.MonthGridView
import com.runningcoach.ui.Page
import com.runningcoach.ui.PlanPreview
import com.runningcoach.ui.Stepper
import com.runningcoach.ui.SuggestionsState
import com.runningcoach.ui.WriteRule
import com.runningcoach.ui.cardTitle
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.DateField
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Notice
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.Tone
import com.runningcoach.ui.format
import com.runningcoach.ui.theme.Spacing
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlinx.datetime.minusMonth
import kotlinx.datetime.plusMonth
import kotlinx.datetime.yearMonth
import kotlin.time.Clock

/** The shared screens the preview shows, each with [PreviewData]'s synthetic athlete. */
internal enum class PreviewScreen(
    val label: String,
) {
    COMPONENTS("Components"),
    DASHBOARD("Dashboard"),
    CALENDAR("Calendar"),
    PLAN("Plan"),
    SUGGESTIONS("Suggestions"),
}

/** The shared dashboard over synthetic state; Refresh and the cards' links do nothing here. */
@Composable
internal fun DashboardPreview() {
    val state = remember { PreviewData.dashboard() }
    DashboardContent(state, SuggestionsState(), PreviewData.ATHLETE, { Clock.System.now() }, {}, { _: AppTab -> })
}

/**
 * The shared month grid and legend: the arrows step months, a chip or span selects it, and a press-and-drag over empty
 * day space marks days, as on desktop; nothing is written.
 */
@Composable
internal fun CalendarPreview() {
    var month by remember { mutableStateOf(PreviewData.TODAY.yearMonth) }
    val weeks = remember(month) { PreviewData.calendar(month) }
    var selection by remember(month) { mutableStateOf<CalendarSelection?>(null) }
    var anchor by remember { mutableStateOf<LocalDate?>(null) }
    var marked by remember(month) { mutableStateOf<ClosedRange<LocalDate>?>(null) }
    val width = LocalWindowWidth.current
    Page(
        month.format(Dates.monthYear),
        context = PreviewData.ATHLETE,
        actions = {
            IconAction(AppIcons.ChevronLeft, "Previous month", { month = month.minusMonth() })
            IconAction(AppIcons.ChevronRight, "Next month", { month = month.plusMonth() })
        },
    ) {
        val strides = weeks.any { w -> w.days.any { d -> d.entries.any { it.zone == Zone.STRIDE } } }
        Legend(width >= Breakpoints.Medium, strides)
        MonthGridView(
            weeks,
            selection,
            strips = width < Breakpoints.Expanded,
            Modifier.fillMaxWidth(),
            { selection = it },
            { false },
            emptyList(),
            marked,
            DayGestures(
                onClick = { marked = it..it },
                onStart = { day ->
                    anchor = day
                    marked = day..day
                },
                onMove = { day -> anchor?.let { a -> day?.let { marked = minOf(a, it)..maxOf(a, it) } } },
                onEnd = { anchor = null },
            ),
        ) { _, _ -> }
        Selected(selection, marked)
    }
}

@Composable
private fun Selected(
    selection: CalendarSelection?,
    marked: ClosedRange<LocalDate>?,
) {
    val text =
        when (selection) {
            is CalendarSelection.Entry -> "${selection.entry.title}, ${selection.entry.date.format(Dates.weekdayDayMonth)}"
            is CalendarSelection.Span -> "${selection.entry.title}: ${selection.entry.dates}"
            null -> marked?.let { "Marked ${it.start.format(Dates.dayMonth)} – ${it.endInclusive.format(Dates.dayMonth)}" }
        }
    Muted(text ?: "Select a chip or span, or press and hold on an empty day, then drag across days to mark them.")
}

/** The plan builder's shared inputs, preview and checks for the synthetic plan; nothing is created. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlanPreviewScreen() {
    var week by remember {
        mutableStateOf(
            PreviewData.TODAY.let { today ->
                PreviewData.plan.workouts
                    .first { it.date >= today }
                    .weekIndex
            },
        )
    }
    var runs by remember { mutableStateOf(5) }
    var off by remember { mutableStateOf(setOf(DayOfWeek.FRIDAY)) }
    var start by remember { mutableStateOf<LocalDate?>(PreviewData.plan.spec.startDate) }
    var first by remember { mutableStateOf<LocalDate?>(null) }
    var last by remember { mutableStateOf<LocalDate?>(null) }
    Page("New plan", context = PreviewData.ATHLETE, contextDetail = "Synthetic data") {
        Panel(Modifier.fillMaxWidth()) {
            PanelHeader("Runs per week and available days")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Stepper(
                    runs,
                    PlanRequestValidator.RUNS_PER_WEEK.first,
                    PlanRequestValidator.RUNS_PER_WEEK.last,
                ) { runs = it }
                DayOfWeek.entries.forEach { day ->
                    DayToggle(day, day !in off, if (day == DayOfWeek.WEDNESDAY) "Limited to 45 min" else null) {
                        off = if (day in off) off - day else off + day
                    }
                }
            }
            DateField("Start date", start, { start = it }, { it >= PreviewData.TODAY })
            DateRangeField("Away", first, last, { first = it }, { last = it })
            start?.let { Muted("Starts ${formatDisplayDate(it)}") }
        }
        PlanPreview(PreviewData.plan, week) { week = it }
        ChecksCard(PreviewData.checks())
    }
}

/** A suggestion's shared write rule, title and diff, for a synthetic long-run trim; nothing is accepted. */
@Composable
internal fun SuggestionsPreview() {
    val suggestion = PreviewData.suggestion
    Page("Suggestions", context = PreviewData.ATHLETE, contextDetail = "Synthetic data") {
        WriteRule(PreviewData.ATHLETE)
        Panel(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(cardTitle(suggestion, LocalUnits.current), style = MaterialTheme.typography.titleSmall)
            }
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Text(suggestion.reason, style = MaterialTheme.typography.bodyMedium)
                DiffView(suggestion)
                Muted(suggestion.citation)
            }
        }
        Notice("The triage list, Accept and Reject need the desktop suggestions holder, so they are not shown here.", tone = Tone.PRIMARY)
    }
}
