package com.runningcoach.ui

import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppSession
import com.runningcoach.app.DASHBOARD_WEEKS
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.planCeiling
import com.runningcoach.app.trainingMethod
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.wellnessSeries
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlin.time.Instant

/**
 * This device's preferences as the Dashboard reads them for an athlete and the plan applied to them: null when this
 * device cannot know them, as a browser without a record of the plan's history.
 */
fun interface DashboardPreferences {
    suspend fun load(
        athleteId: String,
        planId: Long?,
    ): AppPreferences?
}

/**
 * Loads the dashboard for the selected athlete on every platform, and again whenever another athlete is selected or
 * [changes] says something it shows may have changed (a plan created or applied, a suggestion accepted, a move saved).
 * [preferences] are this device's; where it keeps no record of the applied plan, the plan's details come from its
 * folder, as intervals.icu shares them (SPEC "Storage"). An intervals.icu failure reads as [loadError] says.
 */
class DashboardHolder(
    private val session: AppSession,
    private val scope: CoroutineScope,
    private val preferences: DashboardPreferences,
    changes: Flow<Any?>,
    loadError: (IntervalsApiException) -> String,
    private val log: (String) -> Unit,
) {
    private val mutableState = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = mutableState.asStateFlow()
    private val loads =
        PortableLoadRunner(scope, loadError, log) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }

    init {
        refresh()
        scope.launch {
            session.selectedAthleteId.drop(1).collect {
                // Never show the previous athlete's data under the new selection, even if the reload fails.
                mutableState.value = DashboardState()
                refresh()
            }
        }
        scope.launch { changes.collect { refresh() } }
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
            val activities = session.reads.activities(from, today)
            val wellness = session.reads.wellness(from, today.plusWeeks(FITNESS_WEEKS_AHEAD))
            mutableState.update {
                it.copy(
                    today = today,
                    recent = activities.filter { a -> a.type in RUN_TYPES }.sortedByDescending { a -> a.startDateLocal },
                    weeks = Analytics.weeklyVolumes(activities, from, today),
                    wellness = wellnessSeries(wellness.filter { r -> r.date <= today }),
                    fitness = fitnessView(wellness, today),
                )
            }
            val planId = trainingPlan.trainingPlanId
            val known = preferences.load(athleteId, planId)
            val storedRecord = planId?.let { known?.plans?.get(it.toString()) }
            val record =
                storedRecord?.takeIf {
                    it.folderId == planId && it.ownerId == session.ownerId && it.athleteId == athleteId
                }
            // Where this device keeps no record of the plan, its folder's shared details stand in for it.
            val details = record ?: planId?.let { sharedDetails(it, athleteId) }
            val prefs =
                (known ?: AppPreferences()).let { p ->
                    if (planId != null && record == null && details != null) p.withPlan(planId, details) else p
                }
            val read =
                try {
                    val workouts = planId?.let { session.folderWorkouts(it) }.orEmpty()
                    // As the analysis classifies them, so the season, the easy/harder split and the ceiling agree with Suggestions.
                    val analysed =
                        trainingPlan.trainingPlanStartDate?.let {
                            AnalysisService.classify(
                                FolderSnapshot(planId ?: 0L, trainingPlan.trainingPlan?.name.orEmpty(), LocalDate.parse(it)),
                                workouts,
                                details,
                            )
                        }
                    analysed to planContext(trainingPlan, record, details, workouts, analysed, today, activities, athleteId)
                } catch (e: IntervalsApiException) {
                    log("Dashboard plan context unavailable: HTTP ${e.status ?: "network"}")
                    null
                }
            mutableState.update {
                it.copy(
                    plan = read?.second,
                    planUnavailable = read == null,
                    noPlanApplied = planId == null,
                    localRecordMissing = known == null || (planId != null && record == null),
                )
            }
            val unit = details.trainingMethod.volumeUnit
            // The athlete's own ceiling shows even when the plan cannot be read; otherwise the plan's, from the classification
            // the plan context already made, with no further read.
            val ceiling =
                if (unit == VolumeUnit.DISTANCE_M) {
                    Analytics.effectiveCeiling(prefs.athletes[athleteId]?.volumeCeilingMeters, null, null)
                        ?: read?.let { (analysed, _) ->
                            // A plan applied with no start date can't be classified; its stored peak still stands.
                            planCeiling(prefs.settings(athleteId), unit, analysed, applied = true, details) ?: details?.peakCeiling
                        }
                } else {
                    null
                }
            mutableState.update {
                it.copy(
                    ceilingM = ceiling,
                    loadedAt = if (read != null) now() else it.loadedAt,
                )
            }
        }

    /** Plan [planId]'s details as its folder in the owner's library shares them; null when it shares none or is unreadable. */
    private suspend fun sharedDetails(
        planId: Long,
        athleteId: String,
    ): PlanRecord? =
        try {
            session
                .ownerFolders()
                .firstOrNull { it.id == planId }
                ?.takeIf { it.athleteId == session.ownerId }
                ?.let { (PlanDetailsBlock.read(it.description, session.ownerId, athleteId, planId) as? PlanDetailsRead.Found)?.record }
        } catch (e: IntervalsApiException) {
            log("Plan details read failed: HTTP ${e.status ?: "network"}")
            null
        }

    private fun AppPreferences.withPlan(
        planId: Long,
        record: PlanRecord,
    ) = copy(plans = plans + (planId.toString() to record))

    /** The session clock's now, which "Updated … ago" is measured to. */
    fun now(): Instant = session.now()

    /**
     * The plan context around [today] for [athleteId]'s [trainingPlan], whose folder holds [workouts], whose [record] this
     * device keeps and whose [details] are known, that record or the folder's shared one, and which [analysed] classifies; [activities] are the dashboard's,
     * which the plan's workouts are matched to through the events they are paired with: by their plan link, or for an event whose link a move dropped, by the record's map, as the calendar
     * and the analysis match them (move SPEC AC 132, 133).
     */
    private suspend fun planContext(
        trainingPlan: TrainingPlanDto,
        record: PlanRecord?,
        details: PlanRecord?,
        workouts: List<PlanWorkout>,
        analysed: AnalysedPlan?,
        today: LocalDate,
        activities: List<RunActivity>,
        athleteId: String,
    ): PlanContext {
        val planId = trainingPlan.trainingPlanId
        val monday = mondayOnOrBefore(today)
        val last = monday.plusWeeks(PLANNED_WEEKS_AHEAD + 1L).minusDays(1)
        // Read once: the lookback before this week also holds the past weeks' workouts the runs were paired with.
        val read = session.reads.eventsWithLookback(monday, last)
        val events = CalendarEventRanges.overlapping(read, monday, last)
        val thisWeeksRuns = activities.filter { it.startDateLocal.date >= monday }
        val moved = MovedEvents.of(record, planId, session.ownerId, athleteId, read)
        val entries = MonthGrid.entries(events, thisWeeksRuns, workouts.associateBy { it.id }, today, moved, record.walksCountedIn)
        val until = today.plusDays(UPCOMING_DAYS.toLong())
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
            activeSpan = EventSpans.covering(EventSpans.spans(events), today).firstOrNull { it.kind.illness },
            planWeek =
                trainingPlan.trainingPlanStartDate?.let { start ->
                    workouts.maxOfOrNull { it.day }?.let {
                        planWeek(LocalDate.parse(start), it, today, details?.requestedStartDate?.let(LocalDate::parse))
                    }
                },
            season = analysed?.let { seasonOf(it, trainingPlan.trainingPlan?.name, details, today) },
            weekSplits = weekSplits(activities) { a -> a.pairedEventId?.let(workoutByEvent::get) },
            pacesEstimated = details?.pacesEstimated == true,
        )
    }

    private fun LocalDate.inWeekOf(monday: LocalDate): Boolean = this >= monday && this < monday.plusWeeks(1)
}
