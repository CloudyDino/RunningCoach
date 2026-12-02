package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DASHBOARD_WEEKS
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessSeries
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The selected athlete's last [DASHBOARD_WEEKS] weeks; [recent] is newest first. */
data class DashboardState(
    val loading: Boolean = false,
    val error: String? = null,
    val recent: List<RunActivity> = emptyList(),
    val weeks: List<WeekVolume> = emptyList(),
    val wellness: List<WellnessSeries> = emptyList(),
)

/** Loads the dashboard for the selected athlete, and again whenever another athlete is selected. */
class DashboardHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = mutableState.asStateFlow()
    private var current: Job? = null

    init {
        refresh()
        // The current athlete is loaded above; only a later selection reloads.
        scope.launch { session.selectedAthleteId.drop(1).collect { refresh() } }
    }

    /** Reloads activities and wellness for today − [DASHBOARD_WEEKS] weeks through today (AC 78), dropping any load in progress. */
    fun refresh(): Job {
        current?.cancel()
        return scope.launch { load() }.also { current = it }
    }

    private suspend fun load() {
        mutableState.update { it.copy(loading = true, error = null) }
        try {
            val today = session.today()
            val from = today.minusWeeks(DASHBOARD_WEEKS.toLong())
            val activities = session.activities(from, today)
            val wellness = session.wellness(from, today)
            mutableState.value =
                DashboardState(
                    recent = activities.sortedByDescending { it.startDateLocal },
                    weeks = Analytics.weeklyVolumes(activities, from, today),
                    wellness = Analytics.wellnessSeries(wellness),
                )
        } catch (e: IntervalsApiException) {
            mutableState.update { it.copy(loading = false, error = e.message) }
        }
    }
}
