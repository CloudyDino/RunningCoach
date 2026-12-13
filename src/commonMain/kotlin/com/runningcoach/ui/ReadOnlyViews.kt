package com.runningcoach.ui

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.MovedEvents
import com.runningcoach.app.methodId
import com.runningcoach.app.walksCountedIn
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.RunActivity
import kotlinx.datetime.LocalDate
import kotlinx.datetime.YearMonth
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.time.Instant

internal fun preferredUnits(preference: String?): Units = if (preference == "meters") Units.KILOMETRES else Units.MILES

/** Builds read-only views from one captured athlete; network and preference errors are returned to the caller. */
internal class ReadOnlyViews(
    private val reads: AthleteReads,
    private val preferences: suspend (String, Long?) -> AppPreferences?,
    private val now: () -> Instant,
    private val planError: (IntervalsApiException) -> String = { readLoadErrorText(it) },
) {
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
        val folders =
            try {
                reads.ownerFolders()
            } catch (e: IntervalsApiException) {
                println("Plan folders read failed: IntervalsApiException HTTP ${e.status ?: "network"}")
                null
            }
        // A folder the user picked that no longer exists falls back to the applied plan.
        val selectedId =
            folderId?.takeIf { id -> folders == null || folders.any { it.id == id && it.athleteId == reads.ownerId } } ?: planId
        val appliedFolder = folders?.singleOrNull { it.id == planId && it.athleteId == reads.ownerId }
        val selectedFolder = folders?.singleOrNull { it.id == selectedId && it.athleteId == reads.ownerId }
        val appliedRecord =
            planId?.let { id ->
                prefs?.plans?.get(id.toString())?.takeIf {
                    (folders == null || appliedFolder != null) &&
                        it.folderId == id &&
                        it.ownerId == reads.ownerId &&
                        it.athleteId == athleteId
                }
            }
        val record =
            selectedId?.let { id ->
                prefs?.plans?.get(id.toString())?.takeIf {
                    (folders == null || selectedFolder != null) &&
                        it.folderId == id &&
                        it.ownerId == reads.ownerId &&
                        it.athleteId == athleteId
                }
            }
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
        val folder = selectedFolder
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
        val priorPlanCutoff =
            appliedRecord
                ?.takeIf { onApplied }
                ?.requestedStartDate
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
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
                    appliedFolderId = planId,
                    priorPlanNames = folders.orEmpty().associate { it.id to it.name },
                    priorPlanCutoff = priorPlanCutoff,
                )
        return (athlete.name ?: athlete.id) to
            CalendarState(
                folders = folders.orEmpty(),
                methods =
                    prefs
                        ?.plans
                        ?.values
                        .orEmpty()
                        .filter { r ->
                            r.ownerId == reads.ownerId &&
                                r.athleteId == athleteId &&
                                (folders == null || folders.any { it.id == r.folderId && it.athleteId == reads.ownerId })
                        }.mapNotNull { r -> r.methodId?.let { r.folderId to it } }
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
