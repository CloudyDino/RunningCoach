package com.runningcoach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.runningcoach.domain.ReadinessVerdict
import com.runningcoach.domain.formatDuration
import com.runningcoach.ui.components.AppButton
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ButtonKind
import com.runningcoach.ui.components.Cap
import com.runningcoach.ui.components.LegendItem
import com.runningcoach.ui.components.LegendMark
import com.runningcoach.ui.components.MiniFigure
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panel
import com.runningcoach.ui.components.PanelHeader
import com.runningcoach.ui.components.PhaseRibbon
import com.runningcoach.ui.components.RangeBar
import com.runningcoach.ui.components.RibbonLabel
import com.runningcoach.ui.components.Tag
import com.runningcoach.ui.theme.DataStyles
import com.runningcoach.ui.theme.IconSize
import com.runningcoach.ui.theme.Spacing
import com.runningcoach.ui.theme.StripSize
import com.runningcoach.ui.theme.cardTitle
import com.runningcoach.ui.theme.countdown
import com.runningcoach.ui.theme.ext

/** How strongly the ribbon draws a week before this one, and a down week. */
private const val PAST_WEEK_ALPHA = 0.55f
private const val DOWN_WEEK_ALPHA = 0.35f

/** How strongly a readiness bar shades the normal range, and the verdict badge its tone. */
private const val BAND_ALPHA = 0.35f
private const val BADGE_ALPHA = 0.15f

/**
 * The season strip: the race (or, without one, the plan and its weeks left), the plan's weeks as a phase ribbon with
 * this week marked, and the days to go. [compact] keeps the race date, the ribbon without its labels and the countdown.
 */
@Composable
internal fun SeasonCard(
    season: Season,
    compact: Boolean,
) {
    val units = LocalUnits.current
    val colors = ext
    val segments =
        season.weeks.map { w ->
            val color = if (w.race) colors.race else phaseColor(w.phase, colors)
            when {
                w.down -> color.copy(alpha = DOWN_WEEK_ALPHA)
                w.past -> color.copy(alpha = PAST_WEEK_ALPHA)
                else -> color
            }
        }
    val race = season.race
    Panel(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.section)) {
            Column(Modifier.weight(if (compact) 2f else 3f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                val detail = race?.detail(units)
                when {
                    race == null -> {
                        Cap("Plan")
                        OneLine(season.planName, MaterialTheme.typography.cardTitle)
                        if (!compact) Muted(season.weeksLeftText, maxLines = 1)
                    }
                    compact -> {
                        Cap(listOfNotNull(season.planName, race.goalSec?.let { "goal ${formatDuration(it.toLong())}" }).joinToString(" · "))
                        OneLine(race.date.format(Dates.weekdayDayMonth), MaterialTheme.typography.cardTitle)
                    }
                    else -> {
                        Cap("Race · ${season.planName}")
                        OneLine(race.date.format(Dates.weekdayDayMonthYear), MaterialTheme.typography.cardTitle)
                        detail?.let { Muted(it, maxLines = 1) }
                    }
                }
            }
            PhaseRibbon(
                segments,
                Modifier.weight(if (compact) 3f else 6f),
                marker = season.current,
                markerLabel = season.marker,
                labels = if (compact) emptyList() else season.spans.map { RibbonLabel(it.text, it.first, it.weeks) },
            )
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                val countdown = season.countdown
                when {
                    countdown != null && compact -> {
                        OneLine(countdown.first, MaterialTheme.typography.countdown, ext.figure)
                        countdown.second?.let { Muted(it, maxLines = 1) }
                    }
                    countdown != null -> {
                        OneLine(
                            listOfNotNull(countdown.first, countdown.second).joinToString(" "),
                            MaterialTheme.typography.countdown,
                            ext.figure,
                        )
                        Muted(season.position, maxLines = 1)
                    }
                    compact -> {
                        OneLine("${season.weeksLeft}", MaterialTheme.typography.countdown, ext.figure)
                        Muted(if (season.weeksLeft == 1) "week left" else "weeks left", maxLines = 1)
                    }
                    else -> Muted(season.position, maxLines = 1)
                }
            }
        }
    }
}

/** One line of [text] in [style], cut short with an ellipsis. */
@Composable
private fun OneLine(
    text: String,
    style: TextStyle,
    color: Color = MaterialTheme.colorScheme.onSurface,
) = Text(text, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)

/**
 * The Readiness card: the verdict with its icon and the line under it, then HRV, resting HR and sleep, each as its
 * normal range with the last 7 days' value marked. [onTrends] shows or hides the 14-day trend tiles ([trends] says
 * which), null when there are none.
 */
@Composable
internal fun ReadinessCard(
    view: ReadinessView,
    modifier: Modifier = Modifier,
    trends: Boolean = false,
    onTrends: (() -> Unit)? = null,
) {
    val tone =
        when (view.verdict) {
            ReadinessVerdict.READY -> ext.successText
            ReadinessVerdict.EASIER -> ext.attentionText
            ReadinessVerdict.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    val icon =
        when (view.verdict) {
            ReadinessVerdict.READY -> AppIcons.Check
            ReadinessVerdict.EASIER -> AppIcons.Warning
            ReadinessVerdict.UNKNOWN -> AppIcons.Info
        }
    Panel(modifier.fillMaxWidth()) {
        Cap("Readiness · last 7 days")
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
            Box(
                Modifier.size(StripSize.badge).clip(CircleShape).background(tone.copy(alpha = BADGE_ALPHA)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(IconSize.inline), tint = tone)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                Text(view.title, style = MaterialTheme.typography.titleMedium)
                Muted(view.detail)
            }
        }
        val band = ext.success.copy(alpha = BAND_ALPHA)
        view.rows.forEach { row ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                Text(
                    row.title,
                    Modifier.width(StripSize.rangeLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                RangeBar(
                    row.bandStart,
                    row.bandEnd,
                    row.marker,
                    band,
                    if (row.worse) ext.attention else MaterialTheme.colorScheme.onSurface,
                    Modifier.weight(1f),
                )
                Text(
                    row.value,
                    Modifier.width(StripSize.rangeValue),
                    style = DataStyles.table,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (row.worse) ext.attentionText else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        onTrends?.let { AppButton(if (trends) "Hide 14-day trends" else "Show 14-day trends", it, kind = ButtonKind.GHOST) }
    }
}

/**
 * The Fitness card: intervals.icu's fitness, fatigue, form (with its zone) and ramp rate on the latest day on record up
 * to today, then [FitnessChart], its legend and the last projected day's figures; [fitnessEmptyText] in their place
 * with no such day.
 */
@Composable
internal fun FitnessCard(state: DashboardState) {
    val view = state.fitness
    val current = view?.current
    Panel(Modifier.fillMaxWidth()) {
        PanelHeader(
            "Fitness",
            current?.let {
                val date = it.date.format(Dates.weekdayDayMonth)
                if (it.date == state.today) "Today · $date" else date
            },
        )
        if (view == null || current == null) {
            Muted(fitnessEmptyText(state), small = false)
            return@Panel
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.wide), verticalArrangement = Arrangement.spacedBy(Spacing.ml)) {
            MiniFigure(FitnessSeries.FITNESS.label, fitnessFigure(current.fitness))
            MiniFigure(FitnessSeries.FATIGUE.label, fitnessFigure(current.fatigue))
            MiniFigure(FitnessSeries.FORM.label, fitnessFigure(current.form), FormZone.of(current.form).label)
            MiniFigure("Ramp rate", rampRateFigure(current.rampRate))
        }
        FitnessChart(view)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xxl), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            FitnessSeries.entries.forEach { LegendItem(it.label, fitnessColor(it)) }
            if (view.projected.isNotEmpty()) {
                LegendItem(PROJECTED_LABEL, MaterialTheme.colorScheme.onSurfaceVariant, LegendMark.DASHED_LINE)
            }
        }
        projectedText(view)?.let { Muted(it) }
    }
}

/**
 * The suggestions summary: the actionable count, then one row per kind ([suggestionSummary]), each opening Suggestions
 * through [onOpen].
 */
@Composable
internal fun SuggestionsSummaryCard(
    state: SuggestionsState,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = state.context
    val list = context?.suggestions.orEmpty()
    val count = actionableCount(list)
    val rows = suggestionSummary(list, context?.realignableInput, LocalUnits.current)
    Panel(modifier.fillMaxWidth().fillMaxHeight(), spacing = Spacing.s) {
        PanelHeader("Suggestions", badge = count.takeIf { it > 0 }?.let { { Tag("$it") } })
        when {
            state.loading -> Muted("Analysing the plan…")
            rows.isNotEmpty() -> rows.forEach { SummaryRowItem(it, onOpen) }
            else -> Muted(emptySummaryText(state), small = false)
        }
    }
}

/**
 * What the suggestions summary says with no row to show (QA-17): that the analysis failed, that there is no plan, or,
 * only once a plan was analysed, that there is nothing to change.
 */
internal fun emptySummaryText(state: SuggestionsState): String {
    val context = state.context
    return when {
        state.error != null -> "The plan couldn't be analysed. Refresh to try again."
        context == null -> "Not analysed yet."
        context.folderId == null -> "No plan is applied."
        else -> "Nothing to change right now."
    }
}

/** A summary row: its title and muted detail, a chevron, and the whole row opening Suggestions. */
@Composable
private fun SummaryRowItem(
    row: SummaryRow,
    onOpen: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClickLabel = "Open Suggestions", role = Role.Button, onClick = onOpen)
            .padding(vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text(row.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Muted(row.detail, maxLines = 1)
        }
        Icon(AppIcons.ChevronRight, null, Modifier.size(IconSize.inline), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
