package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlin.time.Instant

/** Portable, read-only account access. The caller owns and closes [client]. */
class AthleteReads(
    private val client: IntervalsClient,
    val ownerId: String,
    athleteIds: List<String>,
    private val now: () -> Instant,
    private val fallbackZone: () -> TimeZone,
) {
    private val selection = AthleteSelection(ownerId, athleteIds)

    val athletes: StateFlow<List<String>> = selection.athletes
    val status get() = client.status
    val athleteIds: List<String> get() = selection.athleteIds
    val selectedAthleteId: StateFlow<String> = selection.selectedAthleteId
    val selectionEpoch: Long get() = selection.selectionEpoch
    val selectionChanges = selection.selectionChanges

    fun select(athleteId: String) = selection.select(athleteId)

    fun setCoached(coachedIds: List<String>) = selection.setCoached(coachedIds)

    suspend fun athlete(athleteId: String = selectedAthleteId.value): AthleteDto = client.getAthlete(athleteId)

    suspend fun trainingPlan(athleteId: String = selectedAthleteId.value): TrainingPlanDto = client.getTrainingPlan(athleteId)

    fun today(plan: TrainingPlanDto): LocalDate = athleteDateAtOrFallback(plan.timezone, now(), fallbackZone())

    suspend fun activities(
        oldest: LocalDate,
        newest: LocalDate,
        withIntervalsFor: Set<String> = emptySet(),
        athleteId: String = selectedAthleteId.value,
    ): List<RunActivity> {
        val activities = client.getActivities(athleteId, oldest, newest)
        val detailIds = activities.map { it.id }.filter { it in withIntervalsFor }
        val details = if (detailIds.isEmpty()) emptyMap() else client.getActivityDetails(athleteId, detailIds).associateBy { it.id }
        return activities.map { DtoMapping.activity(it, details[it.id]) }
    }

    /** [runs] with the recorded intervals of those among [ids], so a done workout can say how far off its pace it ran. */
    suspend fun withIntervals(
        runs: List<RunActivity>,
        ids: Set<String>,
        athleteId: String = selectedAthleteId.value,
    ): List<RunActivity> {
        val detailIds = runs.map { it.id }.filter { it in ids }
        if (detailIds.isEmpty()) return runs
        val details = client.getActivityDetails(athleteId, detailIds).associateBy { it.id }
        return runs.map { run -> details[run.id]?.let { run.copy(intervals = DtoMapping.intervals(it)) } ?: run }
    }

    suspend fun activitiesBefore(
        from: LocalDate,
        today: LocalDate,
        athleteId: String = selectedAthleteId.value,
    ): List<RunActivity> =
        activities(
            mondayOnOrBefore(today).minus(Analytics.ESTABLISHED_LOOKBACK_WEEKS, DateTimeUnit.WEEK),
            from.minus(1, DateTimeUnit.DAY),
            athleteId = athleteId,
        ).filter { it.startDateLocal.date < from }

    suspend fun wellness(
        oldest: LocalDate,
        newest: LocalDate,
        athleteId: String = selectedAthleteId.value,
    ): List<WellnessRecord> = client.getWellness(athleteId, oldest, newest).map(DtoMapping::wellness)

    suspend fun events(
        oldest: LocalDate,
        newest: LocalDate,
        athleteId: String = selectedAthleteId.value,
    ): List<CalendarEvent> = client.getEvents(athleteId, oldest, newest).map(DtoMapping::event)

    suspend fun injuryEvents(
        oldest: LocalDate,
        newest: LocalDate,
        athleteId: String = selectedAthleteId.value,
    ): List<CalendarEvent> = client.getEvents(athleteId, oldest, newest, setOf("INJURED", "SICK")).map(DtoMapping::event)

    suspend fun eventsWithLookback(
        from: LocalDate,
        to: LocalDate,
        athleteId: String = selectedAthleteId.value,
    ): List<CalendarEvent> = events(from.minus(EventSpans.READ_LOOKBACK_DAYS, DateTimeUnit.DAY), to, athleteId)

    suspend fun eventsOverlapping(
        from: LocalDate,
        to: LocalDate,
        athleteId: String = selectedAthleteId.value,
    ): List<CalendarEvent> = CalendarEventRanges.overlapping(eventsWithLookback(from, to, athleteId), from, to)

    suspend fun ownerFolders(): List<FolderSnapshot> = client.getFolders(ownerId).map(DtoMapping::folder)

    suspend fun folderWorkouts(folderId: Long): List<PlanWorkout> = client.getWorkouts(ownerId, folderId).map(DtoMapping::workout)
}
