package com.runningcoach.ui

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.DASHBOARD_WEEKS
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.prefsIo
import com.runningcoach.app.trainingMethod
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.CalendarSpan
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WeekVolume
import com.runningcoach.domain.WellnessSeries
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wellnessSeries
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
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
 * Only planned workouts count as planned runs; notes and other calendar events never do. [season] is the plan's season
 * strip, null without a start date or workouts, and [weekSplits] the easy and harder running, by week's Monday, of the
 * runs paired with the plan's workouts. [pacesEstimated] marks a plan whose record says its paces were estimated from the
 * easy runs (QA-1).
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
    val season: Season? = null,
    val weekSplits: Map<LocalDate, WeekSplit> = emptyMap(),
    val pacesEstimated: Boolean = false,
) {
    val plannedDistanceThisWeekM: Double get() = thisWeek.sumOf { it.plannedDistanceM ?: 0.0 }
}

/**
 * The selected athlete's last [DASHBOARD_WEEKS] weeks; [recent] is their runs, newest first. [plan] is null until it is
 * read, and stays null with [planUnavailable] set when it could not be read; [noPlanApplied] says the athlete has no
 * applied plan, which the training-plan read knows even when the calendar around today could not be read (QA-17).
 * [ceilingM] is the effective ceiling the weekly chart marks, null for none; [loadedAt] is when the last load finished
 * reading everything, kept as it was by a load that could not (QA-17: never "Updated just now" over a failed read).
 * [wellness] runs through today; [fitness] is null until wellness is read.
 */
data class DashboardState(
    val loading: Boolean = false,
    val error: String? = null,
    val today: LocalDate? = null,
    val recent: List<RunActivity> = emptyList(),
    val weeks: List<WeekVolume> = emptyList(),
    val wellness: List<WellnessSeries> = emptyList(),
    val fitness: FitnessView? = null,
    val plan: PlanContext? = null,
    val planUnavailable: Boolean = false,
    val noPlanApplied: Boolean = false,
    val ceilingM: Double? = null,
    val loadedAt: Instant? = null,
)

/**
 * Loads the dashboard for the selected athlete, and again whenever another athlete is selected or a write finishes;
 * [analysis] supplies the chart's effective ceiling.
 */
class DashboardHolder(
    private val session: AthleteSession,
    private val scope: CoroutineScope,
    private val analysis: AnalysisService = AnalysisService(session),
) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope, session) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }

    init {
        refresh()
        session.onAthleteChange(scope) {
            // Never show the previous athlete's data under the new selection, even if the reload fails.
            mutableState.value = DashboardState()
            refresh()
        }
        // A finished write (a plan created or applied, a suggestion accepted, a move saved) may change the applied plan
        // and the workouts shown.
        scope.launch {
            session.writes.finishedWrites
                .drop(1)
                .collect { refresh() }
        }
    }

    /**
     * Reloads activities for today − [DASHBOARD_WEEKS] weeks through today (AC 78) and wellness from then through
     * today + [FITNESS_WEEKS_AHEAD] weeks, one read for the tiles and the Fitness card, dropping any load in progress;
     * then the calendar and applied plan around today. A plan that cannot be read leaves [DashboardState.plan] null and
     * sets [DashboardState.planUnavailable].
     */
    fun refresh(): Job =
        loads.launch {
            val athleteId = session.selectedAthleteId.value
            val trainingPlan = session.trainingPlan(athleteId)
            val today = session.today(trainingPlan)
            val from = today.minusWeeks(DASHBOARD_WEEKS.toLong())
            val activities = session.activities(from, today)
            val wellness = session.wellness(from, today.plusWeeks(FITNESS_WEEKS_AHEAD))
            mutableState.update {
                it.copy(
                    today = today,
                    recent = activities.filter { a -> a.type in RUN_TYPES }.sortedByDescending { a -> a.startDateLocal },
                    weeks = Analytics.weeklyVolumes(activities, from.toKotlinLocalDate(), today.toKotlinLocalDate()),
                    wellness = wellnessSeries(wellness.filter { r -> r.date <= today.toKotlinLocalDate() }),
                    fitness = fitnessView(wellness, today),
                )
            }
            val prefs = preferences()
            val planId = trainingPlan.trainingPlanId
            val read =
                try {
                    val workouts = planId?.let { session.folderWorkouts(it) }.orEmpty()
                    workouts to
                        planContext(trainingPlan, planId?.let { prefs.plans[it.toString()] }, workouts, today, activities, athleteId)
                } catch (e: IntervalsApiException) {
                    session.services.logger("Dashboard plan context unavailable: ${e.message}")
                    null
                }
            mutableState.update { it.copy(plan = read?.second, planUnavailable = read == null, noPlanApplied = planId == null) }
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
            mutableState.update {
                it.copy(
                    ceilingM = ceiling,
                    loadedAt =
                        if (read !=
                            null
                        ) {
                            session.services.clock.instant()
                        } else {
                            it.loadedAt
                        },
                )
            }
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

    /**
     * The plan context around [today] for [athleteId]'s [trainingPlan], whose folder holds [workouts] and whose stored
     * [record] it has; [activities] are the dashboard's, which the plan's workouts are matched to through the events they
     * are paired with: by their plan link, or for an event whose link a move dropped, by the record's map, as the calendar
     * and the analysis match them (move SPEC AC 132, 133).
     */
    private suspend fun planContext(
        trainingPlan: TrainingPlanDto,
        record: PlanRecord?,
        workouts: List<PlanWorkout>,
        today: LocalDate,
        activities: List<RunActivity>,
        athleteId: String,
    ): PlanContext {
        val planId = trainingPlan.trainingPlanId
        val monday = mondayOnOrBefore(today)
        val last = monday.plusWeeks(PLANNED_WEEKS_AHEAD + 1L).minusDays(1)
        // Read once: the lookback before this week also holds the past weeks' workouts the runs were paired with.
        val read = session.eventsWithLookback(monday, last)
        val events = CalendarEventRanges.overlapping(read, monday.toKotlinLocalDate(), last.toKotlinLocalDate())
        val thisWeeksRuns = activities.filter { it.startDateLocal.date.toJavaLocalDate() >= monday }
        val moved = MovedEvents.of(record, planId, session.ownerId, athleteId, read)
        val entries = MonthGrid.entries(events, thisWeeksRuns, workouts.associateBy { it.id }, today, moved, record.walksCountedIn)
        val until = today.plusDays(UPCOMING_DAYS.toLong())
        val start = trainingPlan.trainingPlanStartDate?.let(LocalDate::parse)
        val analysed =
            start?.let {
                // As the analysis classifies them, so the season and the easy/harder split agree with Suggestions.
                AnalysisService.classify(
                    FolderSnapshot(planId ?: 0L, trainingPlan.trainingPlan?.name.orEmpty(), it.toKotlinLocalDate()),
                    workouts,
                    record,
                )
            }
        val workoutByEvent =
            analysed
                ?.workouts
                ?.associateBy { it.workout.id }
                ?.let { byId -> read.mapNotNull { e -> (e.planWorkoutId ?: moved[e.id])?.let(byId::get)?.let { e.id to it } }.toMap() }
                .orEmpty()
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
            activeSpan = EventSpans.covering(EventSpans.spans(events), today.toKotlinLocalDate()).firstOrNull { it.kind.illness },
            planWeek =
                trainingPlan.trainingPlanStartDate?.let { start ->
                    workouts.maxOfOrNull { it.day }?.let {
                        planWeek(LocalDate.parse(start), it, today, record?.requestedStartDate?.let(LocalDate::parse))
                    }
                },
            season = analysed?.let { seasonOf(it, trainingPlan.trainingPlan?.name, record, today) },
            weekSplits = weekSplits(activities) { a -> a.pairedEventId?.let(workoutByEvent::get) },
            pacesEstimated = record?.pacesEstimated == true,
        )
    }

    /**
     * The season strip of [plan], named [name]: its race is [record]'s goal race, else the plan's race workout, with
     * the record's distance and goal; down weeks are the record's.
     */
    private fun seasonOf(
        plan: AnalysedPlan,
        name: String?,
        record: PlanRecord?,
        today: LocalDate,
    ): Season? {
        val start = plan.folder.startDate?.toJavaLocalDate() ?: return null
        val raceDate =
            record?.goalRaceDate?.let(LocalDate::parse)
                ?: plan.workouts
                    .filter { it.kind == WorkoutKind.RACE }
                    .minOfOrNull { it.date }
                    ?.toJavaLocalDate()
        val race =
            raceDate?.let { date ->
                SeasonRace(date, record?.raceDistanceMeters?.takeIf { record.goalRaceDate != null }, record?.goalTimeSec)
            }
        return season(
            name ?: "Plan",
            start,
            (0 until plan.weekCount).map(plan::weekVolume),
            today,
            race,
            plan.leadInWeeks,
            record?.downWeekIndexes.orEmpty().toSet(),
        )
    }

    private fun LocalDate.inWeekOf(monday: LocalDate): Boolean = this >= monday && this < monday.plusWeeks(1)
}
