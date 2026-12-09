package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/**
 * The Dashboard of [athleteId], named [athleteName], on every platform: [holder]'s figures and plan, and [summary]'s
 * analysis of that athlete for the suggestions card. [onRefresh] loads it again; [onNavigate] opens another page.
 */
@Composable
internal fun DashboardScreen(
    holder: DashboardHolder,
    summary: SuggestionsSummary,
    athleteId: String,
    athleteName: String?,
    onRefresh: () -> Unit,
    onNavigate: (AppTab) -> Unit,
) {
    val state by holder.state.collectAsState()
    val summaryState by summary.state.collectAsState()
    val suggestions = summaryState.suggestions.takeIf { summaryState.athleteId == athleteId } ?: SuggestionsState()
    DashboardContent(state, suggestions, athleteName, holder::now, onRefresh, onNavigate)
}
