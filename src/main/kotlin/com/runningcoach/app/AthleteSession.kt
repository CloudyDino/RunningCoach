package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodBands
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WellnessRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.io.Closeable
import java.time.Clock
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId

/** Weeks of activity history the dashboard shows, ending today. */
const val DASHBOARD_WEEKS = 12

/** Years of calendar events read from today when looking at an applied plan's future workouts (AC 91, 92). */
const val FUTURE_EVENT_YEARS = 10L

/** Today's date in [timezone] (the athlete's `/training-plan` zone), or in [clock]'s zone when it is absent or invalid (AC 79). */
fun todayFor(
    timezone: String?,
    clock: Clock,
): LocalDate {
    val zone =
        timezone?.let {
            try {
                ZoneId.of(it)
            } catch (e: DateTimeException) {
                null
            }
        } ?: clock.zone
    return LocalDate.now(clock.withZone(zone))
}

/** [method]'s bands at [vdot], or null when either is unknown or the VDOT is too extreme for the method to compute bands. */
fun bandsOrNull(
    method: TrainingMethod?,
    vdot: Double?,
): MethodBands? {
    if (method == null || vdot == null) return null
    return runCatching { method.bands(vdot) }.getOrNull()
}

/**
 * One connected intervals.icu account. Athlete-scoped reads go to the [selectedAthleteId] (AC 77); folders and
 * workouts always live under [ownerId], the account the API key belongs to. [athleteIds] is the owner followed by
 * every coached athlete, none repeated (AC 76). The session owns [client] and closes it on [close].
 */
class AthleteSession(
    val client: IntervalsClient,
    val ownerId: String,
    val athleteIds: List<String>,
    val services: AppServices,
) : Closeable {
    init {
        require(athleteIds.firstOrNull() == ownerId && athleteIds.distinct() == athleteIds) {
            "athleteIds must start with the owner and repeat no id: $athleteIds"
        }
    }

    private val selected = MutableStateFlow(ownerId)
    val selectedAthleteId: StateFlow<String> = selected.asStateFlow()

    /** The per-athlete lock every intervals.icu write sequence runs under. */
    val writes = WriteCoordinator()

    /** Held from a folder-name check until that folder's POST, so no two athletes' writes create same-named folders. */
    val ownerFolderNames = Mutex()

    /** Switches every athlete-scoped read to [athleteId], one of [athleteIds]. */
    fun select(athleteId: String) {
        require(athleteId in athleteIds) { "Unknown athlete id: $athleteId" }
        selected.value = athleteId
    }

    /** The plan applied to [athleteId], by default the selected athlete. */
    suspend fun trainingPlan(athleteId: String = selected.value): TrainingPlanDto = client.getTrainingPlan(athleteId)

    /** Today in the selected athlete's `/training-plan` timezone (AC 79). */
    suspend fun today(): LocalDate = today(trainingPlan())

    /** Today in [plan]'s timezone, for a caller that already holds the selected athlete's plan (AC 79). */
    fun today(plan: TrainingPlanDto): LocalDate = todayFor(plan.timezone, services.clock)

    /** The selected athlete's profile. */
    suspend fun athlete(): AthleteDto = client.getAthlete(selected.value)

    /** The selected athlete's activities from [oldest] to [newest]; those in [withIntervalsFor] carry their recorded intervals. */
    suspend fun activities(
        oldest: LocalDate,
        newest: LocalDate,
        withIntervalsFor: Set<String> = emptySet(),
    ): List<RunActivity> {
        val athleteId = selected.value
        val activities = client.getActivities(athleteId, oldest, newest)
        val detailIds = activities.map { it.id }.filter { it in withIntervalsFor }
        val details = if (detailIds.isEmpty()) emptyMap() else client.getActivityDetails(athleteId, detailIds).associateBy { it.id }
        return activities.map { DtoMapping.activity(it, details[it.id]) }
    }

    /** The selected athlete's wellness records from [oldest] to [newest]. */
    suspend fun wellness(
        oldest: LocalDate,
        newest: LocalDate,
    ): List<WellnessRecord> = client.getWellness(selected.value, oldest, newest).map(DtoMapping::wellness)

    /** [athleteId]'s calendar events from [oldest] to [newest], by default the selected athlete's. */
    suspend fun events(
        oldest: LocalDate,
        newest: LocalDate,
        athleteId: String = selected.value,
    ): List<CalendarEvent> = client.getEvents(athleteId, oldest, newest).map(DtoMapping::event)

    /** [athleteId]'s calendar events from [today] through [FUTURE_EVENT_YEARS] years on. */
    suspend fun futureEvents(
        today: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = events(today, today.plusYears(FUTURE_EVENT_YEARS), athleteId)

    /** The owner's workout library folders and plans; coached athletes' plans are written there too. */
    suspend fun ownerFolders(): List<FolderSnapshot> = client.getFolders(ownerId).map(DtoMapping::folder)

    /** The workouts of the owner's folder [folderId], in creation order. */
    suspend fun folderWorkouts(folderId: Long): List<PlanWorkout> = client.getWorkouts(ownerId, folderId).map(DtoMapping::workout)

    override fun close() = client.close()

    companion object {
        /** The session's athlete list: [ownerId] then [coachedIds], none repeated (AC 76). */
        fun athleteIds(
            ownerId: String,
            coachedIds: List<String>,
        ): List<String> = (listOf(ownerId) + coachedIds).distinct()
    }
}
