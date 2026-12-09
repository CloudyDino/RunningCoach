package com.runningcoach.ui

import com.runningcoach.app.AthleteReads
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * The athlete switcher's summary of every listed athlete's week, read the same way for each, the selected one included,
 * with GET requests only, on the desktop and the web alike. [weekOf] reads an athlete's week ([athleteWeekProgress]),
 * null with no plan applied; [pendingWritable] is the writable suggestions each athlete's last analysis left, which flag
 * that athlete (SPEC AC 101, 102). An athlete whose read fails keeps no summary, and [log] says why.
 */
class AthleteSummaries internal constructor(
    scope: CoroutineScope,
    private val athleteIds: () -> List<String>,
    athletes: StateFlow<List<String>>,
    pendingWritable: StateFlow<Map<String, Int>>,
    private val weekOf: suspend (String) -> WeekProgress?,
    private val log: (String) -> Unit,
) {
    private val loads = LoadRunner(scope, { "" }, log) { _, _ -> }

    // Each athlete's week progress as last read, null for one with no plan applied; an athlete never read is absent.
    private val progress = MutableStateFlow<Map<String, WeekProgress?>>(emptyMap())

    /** The summary of each listed athlete whose week has been read; an athlete removed from the list has none. */
    val summaries: StateFlow<Map<String, AthleteSummary>> =
        combine(progress, pendingWritable, athletes) { weeks, pending, ids ->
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
            val ids = athleteIds()
            progress.update { it.filterKeys { id -> id in ids } }
            ids.forEach { id ->
                try {
                    val week = weekOf(id)
                    progress.update { it + (id to week) }
                } catch (e: IntervalsApiException) {
                    log("Week summary unavailable for $id: ${e.message}")
                    progress.update { it - id }
                }
            }
        }
}

/**
 * An athlete's progress through this week's planned workouts on [today], of the plan applied as folder
 * [appliedFolderId], from this week's [runs] and the [events] overlapping it (read from the span lookback, as the
 * Dashboard and the calendar read them, so an illness that began before Monday still excuses this week's days it
 * covers). Counting needs only the events' outcomes, not the workouts behind them; a replaced plan's are those of another
 * folder, excused as the calendar and the Dashboard excuse them (COR-2).
 */
internal fun athleteWeekProgress(
    appliedFolderId: Long,
    today: LocalDate,
    runs: List<RunActivity>,
    events: List<CalendarEvent>,
): WeekProgress {
    val monday = mondayOnOrBefore(today)
    val next = monday.plus(1, DateTimeUnit.WEEK)
    val week =
        MonthGrid
            .entries(events, runs, emptyMap(), today, appliedFolderId = appliedFolderId)
            .filter { it.date >= monday && it.date < next }
    return weekProgress(week, today, runs.count { it.type in RUN_TYPES })
}

/** [athleteId]'s progress through this week's planned workouts, read with [AthleteReads]; null with no plan applied. */
internal suspend fun AthleteReads.weekProgress(athleteId: String): WeekProgress? {
    val plan = trainingPlan(athleteId)
    val folderId = plan.trainingPlanId ?: return null
    val today = today(plan)
    val monday = mondayOnOrBefore(today)
    val runs = activities(monday, today, athleteId = athleteId)
    val events = eventsOverlapping(monday, monday.plus(1, DateTimeUnit.WEEK).minus(1, DateTimeUnit.DAY), athleteId)
    return athleteWeekProgress(folderId, today, runs, events)
}
