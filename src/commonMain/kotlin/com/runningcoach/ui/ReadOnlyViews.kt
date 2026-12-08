package com.runningcoach.ui

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.planCeiling
import com.runningcoach.app.trainingMethod
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wellnessSeries
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.time.Instant

internal data class ReadOnlyDashboard(
    val athleteName: String,
    val state: DashboardState,
    val historyMissing: Boolean,
)

internal fun preferredUnits(preference: String?): Units = if (preference == "meters") Units.KILOMETRES else Units.MILES

/** Builds read-only views from one captured athlete; network and preference errors are returned to the caller. */
internal class ReadOnlyViews(
    private val reads: AthleteReads,
    private val preferences: suspend (String, Long?) -> AppPreferences?,
    private val now: () -> Instant,
    private val planError: (IntervalsApiException) -> String = { readLoadErrorText(it) },
) {
    suspend fun dashboard(athleteId: String): ReadOnlyDashboard {
        val athlete = reads.athlete(athleteId)
        val trainingPlan = reads.trainingPlan(athleteId)
        val today = reads.today(trainingPlan)
        val from = today.minus(12, DateTimeUnit.WEEK)
        val activities = reads.activities(from, today, athleteId = athleteId)
        val wellness = reads.wellness(from, today.plus(FITNESS_WEEKS_AHEAD, DateTimeUnit.WEEK), athleteId)
        val planId = trainingPlan.trainingPlanId
        val prefs = preferences(athleteId, planId)
        val record = planId?.let { prefs?.plans?.get(it.toString()) }
        val details =
            record ?: planId?.let { id ->
                try {
                    val folder = reads.ownerFolders().firstOrNull { it.id == id }
                    if (folder?.athleteId == reads.ownerId) {
                        (PlanDetailsBlock.read(folder.description, reads.ownerId, athleteId, id) as? PlanDetailsRead.Found)?.record
                    } else {
                        null
                    }
                } catch (e: IntervalsApiException) {
                    println("Plan details read failed: IntervalsApiException HTTP ${e.status ?: "network"}")
                    null
                }
            }
        var planFailure: String? = null
        val workouts =
            try {
                planId?.let { reads.folderWorkouts(it) }.orEmpty()
            } catch (e: IntervalsApiException) {
                planFailure = planError(e)
                emptyList()
            }
        val monday = mondayOnOrBefore(today)
        val last = monday.plus(PLANNED_WEEKS_AHEAD + 1, DateTimeUnit.WEEK).minus(1, DateTimeUnit.DAY)
        val events =
            try {
                reads.eventsWithLookback(monday, last, athleteId)
            } catch (e: IntervalsApiException) {
                planFailure = planError(e)
                emptyList()
            }
        val moved = MovedEvents.of(record, planId, reads.ownerId, athleteId, events)
        // With the plan's details known, the season strip, the chart's easy and harder split and its ceiling are what
        // the desktop dashboard shows; without them the browser claims none of them.
        val analysed =
            details?.let { known ->
                trainingPlan.trainingPlanStartDate?.let { start ->
                    AnalysisService.classify(
                        FolderSnapshot(planId ?: 0L, trainingPlan.trainingPlan?.name.orEmpty(), LocalDate.parse(start)),
                        workouts,
                        known,
                    )
                }
            }
        val workoutByEvent =
            analysed
                ?.workouts
                ?.associateBy { it.workout.id }
                ?.let { byId -> events.mapNotNull { e -> (e.planWorkoutId ?: moved[e.id])?.let(byId::get)?.let { e.id to it } }.toMap() }
                .orEmpty()
        val method = details.trainingMethod
        val ceiling =
            if (details != null && planFailure == null && method.volumeUnit == VolumeUnit.DISTANCE_M) {
                planCeiling(prefs?.settings(athleteId) ?: AthleteSettings(), method.volumeUnit, analysed, applied = true, details)
            } else {
                null
            }
        val entries =
            MonthGrid
                .entries(
                    CalendarEventRanges.overlapping(events, monday, last),
                    activities.filter { it.startDateLocal.date >= monday },
                    workouts.associateBy { it.id },
                    today,
                    moved,
                    if (record == null) false else record.walksCountedIn,
                ).map { if (planId != null && record == null) it.copy(plannedDistanceM = null) else it }
        val plan =
            if (planFailure != null) {
                null
            } else {
                PlanContext(
                    planId = planId,
                    planName = trainingPlan.trainingPlan?.name,
                    thisWeek = entries.filter { it.date >= monday && it.date < monday.plus(1, DateTimeUnit.WEEK) },
                    upcoming =
                        entries.filter {
                            it.date >= today &&
                                it.date < today.plus(UPCOMING_DAYS, DateTimeUnit.DAY) &&
                                it.state.planned
                        },
                    plannedWeeks =
                        if (planId != null && record == null) {
                            emptyList()
                        } else {
                            (1..PLANNED_WEEKS_AHEAD).map { n ->
                                val first = monday.plus(n, DateTimeUnit.WEEK)
                                first to
                                    entries
                                        .filter { it.date >= first && it.date < first.plus(1, DateTimeUnit.WEEK) }
                                        .sumOf { it.plannedDistanceM ?: 0.0 }
                            }
                        },
                    paces = if (planId != null && details == null) emptyMap() else WorkoutClassifier.labelledPaces(workouts),
                    activeSpan = EventSpans.covering(EventSpans.spans(events), today).firstOrNull { it.kind.illness },
                    planWeek =
                        details?.let { trainingPlan.trainingPlanStartDate }?.let { start ->
                            workouts.maxOfOrNull { it.day }?.let {
                                planWeek(LocalDate.parse(start), it, today, details.requestedStartDate?.let(LocalDate::parse))
                            }
                        },
                    pacesEstimated = details?.pacesEstimated == true,
                    season = analysed?.let { seasonOf(it, trainingPlan.trainingPlan?.name, details, today) },
                    weekSplits =
                        if (analysed == null) emptyMap() else weekSplits(activities) { a -> a.pairedEventId?.let(workoutByEvent::get) },
                )
            }
        return ReadOnlyDashboard(
            athleteName = athlete.name ?: athlete.id,
            historyMissing = prefs == null || (planId != null && record == null),
            state =
                DashboardState(
                    today = today,
                    recent = activities.filter { it.type in RUN_TYPES }.sortedByDescending { it.startDateLocal },
                    weeks = Analytics.weeklyVolumes(activities, from, today),
                    wellness = wellnessSeries(wellness.filter { it.date <= today }),
                    fitness = fitnessView(wellness, today),
                    plan = plan,
                    planUnavailable = planFailure != null,
                    error = planFailure,
                    noPlanApplied = planId == null,
                    ceilingM = ceiling,
                    loadedAt = now(),
                ),
        )
    }

    suspend fun calendar(
        athleteId: String,
        month: YearMonth?,
    ): Pair<String, CalendarState> {
        val athlete = reads.athlete(athleteId)
        val plan = reads.trainingPlan(athleteId)
        val today = reads.today(plan)
        val shownMonth = month ?: kotlinx.datetime.YearMonth(today.year, today.month)
        val (from, to) = MonthGrid.readSpan(shownMonth)
        val planId = plan.trainingPlanId
        val prefs = preferences(athleteId, planId)
        val record = planId?.let { prefs?.plans?.get(it.toString()) }
        var planFailure: String? = null
        val workouts =
            try {
                planId?.let { reads.folderWorkouts(it) }.orEmpty()
            } catch (e: IntervalsApiException) {
                planFailure = planError(e)
                emptyList()
            }
        val events = reads.eventsWithLookback(from, to, athleteId)
        val activities = withWorkIntervals(reads.activities(from, to, athleteId = athleteId), events, athleteId)
        val moved = MovedEvents.of(record, planId, reads.ownerId, athleteId, events)
        val away =
            prefs
                ?.settings(athleteId)
                ?.awayPeriods
                ?.let(DtoMapping::awaySpans)
                .orEmpty()
        val unfinished =
            workouts.mapNotNull { workout ->
                record
                    ?.deletedWorkouts
                    ?.get(workout.id)
                    ?.takeIf { it.athleteId == athleteId && it.state != DeletionState.COMPLETE }
                    ?.let {
                        val date = LocalDate.parse(it.date)
                        val pending = it.state == DeletionState.PENDING
                        UnfinishedDelete(workout.id, workout.name, date, pending, !pending && date < today)
                    }
            }
        val visibleWorkouts = workouts.filterNot { it.id in record?.recordedDeletions.orEmpty() }
        val deviations = liveDeviations(record, planId, visibleWorkouts)
        val weeks =
            MonthGrid
                .build(
                    shownMonth,
                    events,
                    activities,
                    visibleWorkouts.associateBy { it.id },
                    today,
                    away,
                    moved = moved,
                    walksCounted = if (record == null) false else record.walksCountedIn,
                ).map { week ->
                    if (planId == null || record != null) {
                        week
                    } else {
                        week.copy(
                            plannedDistanceM = 0.0,
                            days = week.days.map { day -> day.copy(entries = day.entries.map { it.copy(plannedDistanceM = null) }) },
                        )
                    }
                }
        return (athlete.name ?: athlete.id) to
            CalendarState(
                appliedPlanId = planId,
                selectedFolderId = planId,
                today = today,
                month = shownMonth,
                weeks = weeks,
                unfinishedDeletes = unfinished,
                deviations = deviations,
                awayUnreadable = prefs == null || (planId != null && record == null),
                error = planFailure,
            )
    }

    /**
     * [record]'s accepted deviations that still apply, by workout, as the desktop calendar lists them: one lapses while a
     * workout it involves is off the date its folder gives it (move SPEC AC 126). The folder is read only when there are any.
     */
    private suspend fun liveDeviations(
        record: PlanRecord?,
        planId: Long?,
        workouts: List<PlanWorkout>,
    ): Map<Long, List<AcceptedDeviation>> {
        val accepted = record?.let(DtoMapping::acceptedDeviations).orEmpty()
        if (accepted.isEmpty() || planId == null) return emptyMap()
        val folder =
            try {
                reads.ownerFolders().firstOrNull { it.id == planId }
            } catch (e: IntervalsApiException) {
                println("Plan folder read failed: IntervalsApiException HTTP ${e.status ?: "network"}")
                null
            }
        val dates =
            (folder?.let { CalendarMapper.folderCalendar(it, workouts) } as? FolderCalendar.Aligned)
                ?.dated
                .orEmpty()
                .associate { (workout, date) -> workout.id to date }
        return PlanDeviations.live(accepted, dates).groupBy { it.workoutId }
    }

    /**
     * [runs] with the recorded intervals of those paired with a workout among [events], as the desktop calendar reads them,
     * so a done workout can say how far off its pace it ran; without them when that read fails, since the grid needs none.
     */
    private suspend fun withWorkIntervals(
        runs: List<RunActivity>,
        events: List<CalendarEvent>,
        athleteId: String,
    ): List<RunActivity> {
        val workouts = events.filter { it.category == CalendarEvent.WORKOUT }.map { it.id }.toSet()
        val paired = runs.filter { it.pairedEventId in workouts }.map { it.id }.toSet()
        return try {
            reads.withIntervals(runs, paired, athleteId)
        } catch (e: IntervalsApiException) {
            println("Activity intervals read failed: IntervalsApiException HTTP ${e.status ?: "network"}")
            runs
        }
    }
}
