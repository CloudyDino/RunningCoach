package com.runningcoach.ui

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.methodId
import com.runningcoach.app.planCeiling
import com.runningcoach.app.trainingMethod
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanDeviations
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
        // As the desktop dashboard does, the plan's workouts give its season, the chart's split and ceiling, paces and plan
        // week; the plan's details refine them where this browser has them, and the desktop's defaults stand in otherwise.
        val analysed =
            trainingPlan.trainingPlanStartDate?.let { start ->
                AnalysisService.classify(
                    FolderSnapshot(planId ?: 0L, trainingPlan.trainingPlan?.name.orEmpty(), LocalDate.parse(start)),
                    workouts,
                    details,
                )
            }
        val workoutByEvent =
            analysed
                ?.workouts
                ?.associateBy { it.workout.id }
                ?.let { byId -> events.mapNotNull { e -> (e.planWorkoutId ?: moved[e.id])?.let(byId::get)?.let { e.id to it } }.toMap() }
                .orEmpty()
        val method = details.trainingMethod
        val ceiling =
            if (planFailure == null && method.volumeUnit == VolumeUnit.DISTANCE_M) {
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
                    record.walksCountedIn,
                )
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
                        (1..PLANNED_WEEKS_AHEAD).map { n ->
                            val first = monday.plus(n, DateTimeUnit.WEEK)
                            first to
                                entries
                                    .filter { it.date >= first && it.date < first.plus(1, DateTimeUnit.WEEK) }
                                    .sumOf { it.plannedDistanceM ?: 0.0 }
                        },
                    paces = WorkoutClassifier.labelledPaces(workouts),
                    activeSpan = EventSpans.covering(EventSpans.spans(events), today).firstOrNull { it.kind.illness },
                    planWeek =
                        trainingPlan.trainingPlanStartDate?.let { start ->
                            workouts.maxOfOrNull { it.day }?.let {
                                planWeek(LocalDate.parse(start), it, today, details?.requestedStartDate?.let(LocalDate::parse))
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

    /**
     * [athleteId]'s calendar for [month], showing [folderId] when given, else the applied plan, as the desktop calendar
     * does: another of the owner's folders shows its workouts as Not applied chips on their dates in place of every
     * plan's workout events (move SPEC AC 11, 12). The folder list feeds the plan picker; it is left empty when it cannot
     * be read.
     */
    suspend fun calendar(
        athleteId: String,
        month: YearMonth?,
        folderId: Long? = null,
    ): Pair<String, CalendarState> {
        val athlete = reads.athlete(athleteId)
        val plan = reads.trainingPlan(athleteId)
        val today = reads.today(plan)
        val shownMonth = month ?: kotlinx.datetime.YearMonth(today.year, today.month)
        val (from, to) = MonthGrid.readSpan(shownMonth)
        val planId = plan.trainingPlanId
        val prefs = preferences(athleteId, planId)
        val appliedRecord = planId?.let { prefs?.plans?.get(it.toString()) }
        val folders =
            try {
                reads.ownerFolders()
            } catch (e: IntervalsApiException) {
                println("Plan folders read failed: IntervalsApiException HTTP ${e.status ?: "network"}")
                emptyList()
            }
        // A folder the user picked that no longer exists falls back to the applied plan.
        val selectedId = folderId?.takeIf { id -> folders.any { it.id == id } } ?: planId
        val record = selectedId?.let { prefs?.plans?.get(it.toString()) }
        var planFailure: String? = null
        val workouts =
            try {
                selectedId?.let { reads.folderWorkouts(it) }.orEmpty()
            } catch (e: IntervalsApiException) {
                planFailure = planError(e)
                emptyList()
            }
        val events = reads.eventsWithLookback(from, to, athleteId)
        val activities = withWorkIntervals(reads.activities(from, to, athleteId = athleteId), events, athleteId)
        val moved = MovedEvents.of(record, selectedId, reads.ownerId, athleteId, events)
        val away =
            prefs
                ?.settings(athleteId)
                ?.awayPeriods
                ?.let(DtoMapping::awaySpans)
                .orEmpty()
        val onApplied = selectedId == planId
        // Unfinished deletions are retried on the applied plan only; another plan lists none here.
        val unfinished =
            if (!onApplied) {
                emptyList()
            } else {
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
            }
        val visibleWorkouts = workouts.filterNot { it.id in record?.recordedDeletions.orEmpty() }
        val folder = folders.firstOrNull { it.id == selectedId }
        val folderCalendar = folder?.let { CalendarMapper.folderCalendar(it, visibleWorkouts) }
        val dates =
            (folderCalendar as? FolderCalendar.Aligned)
                ?.dated
                .orEmpty()
                .associate { (workout, date) -> workout.id to date }
        // Only those that apply: a deviation lapses while a workout it involves is on another date (move SPEC AC 126).
        val deviations = PlanDeviations.live(record?.let(DtoMapping::acceptedDeviations).orEmpty(), dates).groupBy { it.workoutId }
        val unapplied =
            (folderCalendar as? FolderCalendar.Aligned)
                ?.takeIf { selectedId != null && !onApplied }
                ?.let {
                    UnappliedPlan(
                        checkNotNull(selectedId),
                        it.dated,
                        planId,
                        MovedEvents.of(appliedRecord, planId, reads.ownerId, athleteId, events).keys,
                    )
                }
        val weeks =
            MonthGrid
                .build(
                    shownMonth,
                    events,
                    activities,
                    visibleWorkouts.associateBy { it.id },
                    today,
                    away,
                    unapplied,
                    moved = moved,
                    walksCounted = record.walksCountedIn,
                )
        return (athlete.name ?: athlete.id) to
            CalendarState(
                folders = folders,
                methods =
                    prefs
                        ?.plans
                        ?.values
                        .orEmpty()
                        .mapNotNull { r -> r.methodId?.let { r.folderId to it } }
                        .toMap(),
                appliedPlanId = planId,
                selectedFolderId = selectedId,
                calendar = folderCalendar,
                today = today,
                month = shownMonth,
                weeks = weeks,
                unfinishedDeletes = unfinished,
                deviations = deviations,
                awayUnreadable = prefs == null || (planId != null && appliedRecord == null),
                error = planFailure,
            )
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
