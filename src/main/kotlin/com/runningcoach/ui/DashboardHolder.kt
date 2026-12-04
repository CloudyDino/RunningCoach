package com.runningcoach.ui

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DASHBOARD_WEEKS
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.app.trainingMethod
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Loads the dashboard for the selected athlete, and again whenever another athlete is selected; [analysis] supplies the
 * chart's effective ceiling.
 */
class DashboardHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    private val analysis: AnalysisService = AnalysisService(session),
) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }

    init {
        refresh()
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
            val prefs = preferences()
            val planId = trainingPlan.trainingPlanId
            val read =
                try {
                    val workouts = planId?.let { session.folderWorkouts(it) }.orEmpty()
                    workouts to planContext(trainingPlan, planId?.let { prefs.plans[it.toString()] }, workouts, today, activities)
                } catch (e: IntervalsApiException) {
                    session.services.logger("Dashboard plan context unavailable: ${e.message}")
                    null
                }
            mutableState.update { it.copy(plan = read?.second, planUnavailable = read == null) }
            val method = planId?.let { prefs.plans[it.toString()] }.trainingMethod
            val overrideCeiling =
                if (method.volumeUnit == VolumeUnit.DISTANCE_M) {
                    Analytics.effectiveCeiling(prefs.athletes[athleteId]?.volumeCeilingMeters, null, null)
                } else {
                    null
                }
            val ceiling =
                overrideCeiling ?: read?.let { (workouts, _) ->
                    try {
                        analysis.effectiveCeiling(athleteId, planId, workouts, prefs)
                    } catch (e: IntervalsApiException) {
                        session.services.logger("Dashboard ceiling unavailable: ${e.message}")
                        null
                    }
                }
            mutableState.update { it.copy(ceilingM = ceiling, loadedAt = session.services.clock.instant()) }
        }

    /** The preferences file; an unreadable one is logged and read as empty, with no stored ceiling or plan record. */
    private suspend fun preferences(): AppPreferences =
        try {
            session.services.prefsIo("read") { it.load() }
        } catch (e: PreferencesException) {
            session.services.logger("Dashboard preferences unreadable: ${e.message}")
            AppPreferences()
        }

    /** The session clock's now, which "Updated … ago" is measured to. */
    fun now(): Instant = session.services.clock.instant()

    /** The plan context around [today] for [trainingPlan], whose folder holds [workouts] and whose stored [record] it has. */
    private suspend fun planContext(
        trainingPlan: TrainingPlanDto,
        record: PlanRecord?,
        workouts: List<PlanWorkout>,
        today: LocalDate,
        activities: List<RunActivity>,
    ): PlanContext {
        val planId = trainingPlan.trainingPlanId
        val monday = mondayOnOrBefore(today)
        val last = monday.plusWeeks(PLANNED_WEEKS_AHEAD + 1L).minusDays(1)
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
            // Any SICK or INJURED span is named, whatever its availability: the headline says what the calendar holds.
            activeSpan = EventSpans.covering(EventSpans.spans(events), today).firstOrNull { it.kind.illness },
            planWeek =
                trainingPlan.trainingPlanStartDate?.let { start ->
                    workouts.maxOfOrNull { it.day }?.let {
                        planWeek(LocalDate.parse(start), it, today, record?.requestedStartDate?.let(LocalDate::parse))
                    }
                },
        )
    }

    private fun LocalDate.inWeekOf(monday: LocalDate): Boolean = this >= monday && this < monday.plusWeeks(1)
}
