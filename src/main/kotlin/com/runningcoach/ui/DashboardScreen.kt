package com.runningcoach.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

/** [DashboardContent] over the desktop holders: the athlete's name, their dashboard and the suggestions preview. */
@Composable
fun DashboardScreen(
    holder: DashboardHolder,
    suggestions: SuggestionsHolder,
    connect: ConnectHolder,
    onNavigate: (AppTab) -> Unit,
) {
    val state by holder.state.collectAsState()
    val suggestionsState by suggestions.state.collectAsState()
    // The suggestions preview's analysis runs again as soon as it is shown after its inputs changed on another tab.
    LaunchedEffect(suggestionsState.stale) { suggestions.analyseIfStale() }
    val names by connect.state.collectAsState()
    val selected =
        names.session
            ?.selectedAthleteId
            ?.collectAsState()
            ?.value
    DashboardContent(state, suggestionsState, selected?.let(names::nameOf), holder::now, { holder.refresh() }, onNavigate)
}
