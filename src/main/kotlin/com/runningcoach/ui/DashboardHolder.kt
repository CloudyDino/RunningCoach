package com.runningcoach.ui

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DASHBOARD_WEEKS
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.LocalDate

/** Weeks of planned volume the dashboard chart shows after the current week. */
const val PLANNED_WEEKS_AHEAD = 4

/** Days the dashboard lists from today, today included. */
const val UPCOMING_DAYS = 7

/**
 * The selected athlete's calendar around today and the plan applied to them: [planId] is null when no plan is applied;
 * [thisWeek] holds this week's chips, [upcoming] the planned workouts from today over [UPCOMING_DAYS] days,
 * [plannedWeeks] the planned distance of each week after this one, [paces] the plan's pace bands by zone (sec/mi),
 * [activeSpan] the INJURED or SICK span covering today, INJURED first, and [planWeek] today's "week n of N" of the plan.
 * Only planned workouts count as planned runs; notes and other calendar events never do.
 */
data class PlanContext(
    val planId: Long?,
    val planName: String?,
    val thisWeek: List<DayEntry>,
    val upcoming: List<DayEntry>,
    val plannedWeeks: List<Pair<LocalDate, Double>>,
    val paces: Map<Zone, PaceBand>,
    val activeSpan: CalendarSpan? = null,
    val planWeek: String? = null,
) {
    val plannedThisWeek: Int get() = thisWeek.count { it.state.planned }
    val doneThisWeek: Int get() = thisWeek.count { it.state == EntryState.COMPLETED }
    val plannedDistanceThisWeekM: Double get() = thisWeek.sumOf { it.plannedDistanceM ?: 0.0 }
}

/**
 * The selected athlete's last [DASHBOARD_WEEKS] weeks; [recent] is newest first. [plan] is null until it is read, and
 * stays null with [planUnavailable] set when it could not be read. [ceilingM] is the effective ceiling the weekly chart
 * marks, null for none; [loadedAt] is when the last load finished.
 */
data class DashboardState(
    val loading: Boolean = false,
    val error: String? = null,
    val today: LocalDate? = null,
    val recent: List<RunActivity> = emptyList(),
    val weeks: List<WeekVolume> = emptyList(),
    val wellness: List<WellnessSeries> = emptyList(),
    val plan: PlanContext? = null,
    val planUnavailable: Boolean = false,
    val ceilingM: Double? = null,
    val loadedAt: Instant? = null,
)

/**
 * What the athlete switcher shows for one athlete: the "this week" [subtitle], whether the athlete is [flagged] for
 * attention, and whether the subtitle reports missed runs, the [attention] it is coloured for (SPEC AC 101, 102).
 */
data class AthleteSummary(
    val subtitle: String,
    val flagged: Boolean,
    val attention: Boolean = false,
)

/**
 * Loads the dashboard for the selected athlete, and again whenever another athlete is selected. [pendingWritable] is
 * the writable suggestions each athlete's last analysis left, which flag that athlete in the switcher.
 */
class DashboardHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    pendingWritable: StateFlow<Map<String, Int>> = MutableStateFlow(emptyMap()),
) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }
    private val summaryLoads = LoadRunner(scope) { _, _ -> }
    private val analysis = AnalysisService(session)

    // Each athlete's week progress as last read, null for one with no plan applied; an athlete never read is absent.
    private val progress = MutableStateFlow<Map<String, WeekProgress?>>(emptyMap())

    /** The switcher's summary of each athlete whose week has been read (SPEC AC 101, 102). */
    val athleteSummaries: StateFlow<Map<String, AthleteSummary>> =
        combine(progress, pendingWritable) { weeks, pending ->
            weeks.mapValues { (id, week) ->
                AthleteSummary(week.switcherSubtitle(), attentionFlag(week, pending[id] ?: 0), (week?.missed ?: 0) > 0)
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    init {
        refresh()
        loadSummaries()
        session.onAthleteChange(scope) {
            // Never show the previous athlete's data under the new selection, even if the reload fails.
            mutableState.value = DashboardState()
            refresh()
        }
    }

    /**
     * Reloads activities and wellness for today − [DASHBOARD_WEEKS] weeks through today (AC 78), dropping any load in
     * progress, then the calendar and applied plan around today; a plan that cannot be read leaves [DashboardState.plan]
     * null and sets [DashboardState.planUnavailable].
     */
    fun refresh(): Job =
        loads.launch {
            val athleteId = session.selectedAthleteId.value
            val trainingPlan = session.trainingPlan(athleteId)
            val today = session.today(trainingPlan)
            val from = today.minusWeeks(DASHBOARD_WEEKS.toLong())
            val activities = session.activities(from, today)
            val wellness = session.wellness(from, today)
            mutableState.update {
                it.copy(
                    today = today,
                    recent = activities.sortedByDescending { a -> a.startDateLocal },
                    weeks = Analytics.weeklyVolumes(activities, from, today),
                    wellness = Analytics.wellnessSeries(wellness),
                )
            }
            val plan =
                try {
                    planContext(trainingPlan, today, activities)
                } catch (e: IntervalsApiException) {
                    session.services.logger("Dashboard plan context unavailable: ${e.message}")
                    null
                }
            mutableState.update { it.copy(plan = plan, planUnavailable = plan == null) }
            if (plan != null) progress.update { it + (athleteId to mutableState.value.weekProgress.takeIf { plan.planId != null }) }
            val ceiling =
                try {
                    analysis.effectiveCeiling(athleteId)
                } catch (e: IntervalsApiException) {
                    session.services.logger("Dashboard ceiling unavailable: ${e.message}")
                    null
                }
            mutableState.update { it.copy(ceilingM = ceiling, loadedAt = session.services.clock.instant()) }
        }

    /** The session clock's now, which "Updated … ago" is measured to. */
    fun now(): Instant = session.services.clock.instant()

    /**
     * Reads this week's progress for every athlete but the selected one, whose own load gives theirs, dropping any such
     * read in progress; an athlete whose read fails keeps no summary.
     */
    fun loadSummaries(): Job =
        summaryLoads.launch {
            val selected = session.selectedAthleteId.value
            session.athleteIds.filter { it != selected }.forEach { id ->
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
        val today = session.today(plan)
        val monday = mondayOnOrBefore(today)
        val runs = session.activities(monday, today, athleteId = athleteId)
        val events = session.events(monday, monday.plusWeeks(1).minusDays(1), athleteId)
        // Counting needs only the events' outcomes, not the workouts behind them.
        val week = MonthGrid.entries(events, runs, emptyMap(), today).filter { it.date.inWeekOf(monday) }
        return weekProgress(week, today, runs.count { it.type in RUN_TYPES })
    }

    private suspend fun planContext(
        trainingPlan: TrainingPlanDto,
        today: LocalDate,
        activities: List<RunActivity>,
    ): PlanContext {
        val planId = trainingPlan.trainingPlanId
        val monday = mondayOnOrBefore(today)
        val last = monday.plusWeeks(PLANNED_WEEKS_AHEAD + 1L).minusDays(1)
        val workouts = planId?.let { session.folderWorkouts(it) }.orEmpty()
        val events = session.eventsOverlapping(monday, last)
        val thisWeeksRuns = activities.filter { it.startDateLocal.toLocalDate() >= monday }
        val entries = MonthGrid.entries(events, thisWeeksRuns, workouts.associateBy { it.id }, today)
        val until = today.plusDays(UPCOMING_DAYS.toLong())
        return PlanContext(
            planId = planId,
            planName = trainingPlan.trainingPlan?.name,
            thisWeek = entries.filter { it.date.inWeekOf(monday) },
            upcoming = entries.filter { it.date >= today && it.date < until && it.state.planned },
            plannedWeeks =
                (1..PLANNED_WEEKS_AHEAD).map { n ->
                    val start = monday.plusWeeks(n.toLong())
                    start to entries.filter { it.date.inWeekOf(start) }.sumOf { it.plannedDistanceM ?: 0.0 }
                },
            paces = WorkoutClassifier.labelledPaces(workouts),
            activeSpan = EventSpans.covering(EventSpans.spans(events), today).firstOrNull { it.kind.illness },
            planWeek =
                trainingPlan.trainingPlanStartDate?.let { start ->
                    workouts.maxOfOrNull { it.day }?.let { planWeek(LocalDate.parse(start), it, today) }
                },
        )
    }

    private fun LocalDate.inWeekOf(monday: LocalDate): Boolean = this >= monday && this < monday.plusWeeks(1)
}
