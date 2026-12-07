package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate

/**
 * What the athlete switcher shows for one athlete: the "this week" [subtitle], whether the athlete is [flagged] for
 * attention, and whether the athlete has [missedRuns] this week, which the subtitle is coloured for (SPEC AC 101, 102).
 */
data class AthleteSummary(
    val subtitle: String,
    val flagged: Boolean,
    val missedRuns: Boolean = false,
)

/**
 * The athlete switcher's summary of every listed athlete's week, read the same way for each, the selected one included,
 * with GET requests only. [pendingWritable] is the writable suggestions each athlete's last analysis left, which flag
 * that athlete (SPEC AC 101, 102).
 */
class AthleteSummariesHolder(
    private val session: AthleteSession,
    scope: CoroutineScope,
    pendingWritable: StateFlow<Map<String, Int>> = MutableStateFlow(emptyMap()),
) {
    private val loads = LoadRunner(scope, session) { _, _ -> }

    // Each athlete's week progress as last read, null for one with no plan applied; an athlete never read is absent.
    private val progress = MutableStateFlow<Map<String, WeekProgress?>>(emptyMap())

    /** The summary of each listed athlete whose week has been read; an athlete removed from the list has none. */
    val summaries: StateFlow<Map<String, AthleteSummary>> =
        combine(progress, pendingWritable, session.athletes) { weeks, pending, ids ->
            weeks.filterKeys { it in ids }.mapValues { (id, week) -> athleteSummary(week, pending[id] ?: 0) }
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    init {
        load()
    }

    /**
     * Reads this week's progress for every listed athlete, dropping any such read in progress and the weeks of athletes
     * no longer listed; an athlete whose read fails keeps no summary.
     */
    fun load(): Job =
        loads.launch {
            val ids = session.athleteIds
            progress.update { it.filterKeys { id -> id in ids } }
            ids.forEach { id ->
                try {
                    val week = weekOf(id)
                    progress.update { it + (id to week) }
                } catch (e: IntervalsApiException) {
                    session.services.logger("Week summary unavailable for $id: ${e.message}")
                    progress.update { it - id }
                }
            }
        }

    /** [athleteId]'s progress through this week's planned workouts, null with no plan applied. */
    private suspend fun weekOf(athleteId: String): WeekProgress? {
        val plan = session.trainingPlan(athleteId)
        if (plan.trainingPlanId == null) return null
        val today = session.today(plan).toKotlinLocalDate()
        val monday = mondayOnOrBefore(today)
        val runs = session.activities(monday.toJavaLocalDate(), today.toJavaLocalDate(), athleteId = athleteId)
        // From the span lookback, as the Dashboard and the calendar read them, so an illness that began before Monday
        // still excuses this week's days it covers.
        val events = session.eventsOverlapping(monday.toJavaLocalDate(), monday.plusWeeks(1).minusDays(1).toJavaLocalDate(), athleteId)
        // Counting needs only the events' outcomes, not the workouts behind them; a replaced plan's are those of another
        // folder, excused as the calendar and the Dashboard excuse them (COR-2).
        val week =
            MonthGrid
                .entries(events, runs, emptyMap(), today, appliedFolderId = plan.trainingPlanId)
                .filter { it.date >= monday && it.date < monday.plusWeeks(1) }
        return weekProgress(week, today, runs.count { it.type in RUN_TYPES })
    }
}
