package com.runningcoach.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.runningcoach.ui.components.AppIcons
import com.runningcoach.ui.components.ErrorText
import com.runningcoach.ui.components.Hairline
import com.runningcoach.ui.components.IconAction
import com.runningcoach.ui.components.Muted
import com.runningcoach.ui.components.Panes
import com.runningcoach.ui.components.Split
import com.runningcoach.ui.theme.Spacing
import kotlin.time.Instant

private val WebCompactHeaderWidth = 400.dp

/**
 * The season strip, one headline figure and sentence, the weekly chart, today's workout, readiness and the suggestions
 * summary, then fitness, then recent runs, paces and the week ahead, for the athlete named [athleteName]. [now] dates the
 * "Updated" stamp.
 */
@Composable
fun DashboardContent(
    state: DashboardState,
    suggestionsState: SuggestionsState,
    athleteName: String?,
    now: () -> Instant,
    onRefresh: () -> Unit,
    onNavigate: (AppTab) -> Unit,
    showSuggestions: Boolean = true,
) {
    val width = LocalWindowWidth.current
    // Below the Expanded width the two-column card rows stack; below the Medium width the season strip compresses.
    val stack = width < Breakpoints.Expanded
    val plan = state.plan
    val planText = plan?.planName?.let { name -> listOfNotNull(name, plan.planWeek).joinToString(", ") }
    val tiles = wellnessSummaries(state.wellness)
    var trends by remember { mutableStateOf(false) }
    Page(
        "Dashboard",
        context = athleteName,
        contextDetail = planText,
        loading = state.loading,
        actions = {
            // The stamp shows from the Medium width.
            if (width >= Breakpoints.Medium) state.loadedAt?.let { UpdatedStamp(it, now) }
            IconAction(AppIcons.Refresh, "Refresh", onRefresh, enabled = !state.loading)
        },
    ) {
        state.error?.let { ErrorText(it) }
        plan?.season?.let { SeasonCard(it, compact = width < Breakpoints.Medium) }
        Split(stack, 4f, 7f, { Headline(state) }, { VolumeCard(state, compactHeader = !showSuggestions && width < WebCompactHeaderWidth) })
        val readiness = state.readiness
        val cards =
            listOfNotNull<@Composable (Modifier) -> Unit>(
                { m -> TodayCard(state, m, readOnly = !showSuggestions) },
                readiness?.let { view ->
                    { m -> ReadinessCard(view, m, trends, if (tiles.isEmpty()) null else ({ trends = !trends })) }
                },
                if (showSuggestions) ({ m -> SuggestionsSummaryCard(suggestionsState, { onNavigate(AppTab.SUGGESTIONS) }, m) }) else null,
            )
        when {
            // Today, Readiness and Suggestions side by side when wide; Suggestions under the other two at medium widths.
            width >= Breakpoints.Wide -> Panes(false, TODAY_ROW_WEIGHTS.take(cards.size), equalHeight = true) { i, m -> cards[i](m) }
            width >= Breakpoints.Medium && (showSuggestions || cards.size > 2) -> {
                Panes(false, listOf(1f, 1f).take(cards.size - 1), equalHeight = true) { i, m -> cards[i](m) }
                cards.last()(Modifier)
            }
            width >= Breakpoints.Medium -> Panes(false, List(cards.size) { 1f }, equalHeight = true) { i, m -> cards[i](m) }
            else -> cards.forEach { it(Modifier) }
        }
        if (trends) WellnessTiles(tiles)
        FitnessCard(state)
        Split(stack, 7f, 5f, { RecentRuns(state.recent) }, {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.section)) {
                PacesCard(state.plan)
                NextDays(state)
            }
        })
        Hairline()
        Muted("Distances, times and wellness are intervals.icu's own figures; weekly totals count Run, Trail Run and Virtual Run.")
    }
}
