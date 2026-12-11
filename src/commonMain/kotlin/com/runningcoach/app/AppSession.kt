package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WellnessRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** Weeks of activity history the dashboard shows, ending today. */
const val DASHBOARD_WEEKS = 12

/**
 * How a platform's session differs, stated once rather than by platform:
 * - [athleteZoneRequired]: a write's "today" must come from the athlete's own time zone; without one it is refused (the
 *   browser), rather than taken from this device's zone (the desktop).
 * - [ownerScopedFolders]: a folder the owner's list returns without an `athlete_id` is the owner's (the desktop's
 *   legacy reading); otherwise it stays unowned and is never written as anyone's.
 * - [looseCalendarWorkoutEdits] and [looseCalendarWorkoutRecoveryRequired]: see [CalendarEditSession].
 */
data class SessionPolicy(
    val athleteZoneRequired: Boolean = false,
    val ownerScopedFolders: Boolean = false,
    val looseCalendarWorkoutEdits: Boolean = false,
    val looseCalendarWorkoutRecoveryRequired: Boolean = false,
)

/** What [AppSession.verificationToday] says when [SessionPolicy.athleteZoneRequired] and the athlete has no zone. */
const val ATHLETE_ZONE_REQUIRED = "Set your time zone in intervals.icu before editing."

/**
 * One connected intervals.icu account on any platform: the [reads] of the selected athlete (AC 77), the one write gate
 * every write of the session runs under ([writes]), and the platform's [preferences]. Folders and workouts always live
 * under [ownerId], the account the credential belongs to. [now] and [deviceZone] are this device's clock and zone; an
 * athlete's "today" comes from their `/training-plan` zone (AC 79). The session owns [client] and closes it.
 */
open class AppSession(
    final override val client: IntervalsClient,
    val reads: AthleteReads,
    final override val writes: WriteAccess,
    preferences: PreferencesServices,
    private val now: () -> Instant,
    private val deviceZone: () -> TimeZone,
    val policy: SessionPolicy = SessionPolicy(),
    private val log: (String) -> Unit = {},
    val athleteName: (String) -> String = { it },
    displayUnit: DistanceUnit? = DistanceUnit.MI,
) : ConnectedSession,
    CalendarEditSession,
    PlanWriteSession,
    ThresholdSession,
    AcceptSession {
    final override val ownerId: String get() = reads.ownerId

    /** The owner then the coached athletes, as they change. */
    val athletes: StateFlow<List<String>> get() = reads.athletes

    final override val athleteIds: List<String> get() = reads.athleteIds
    final override val selectedAthleteId: StateFlow<String> get() = reads.selectedAthleteId

    /**
     * Counts the changes of the selected athlete, so a write that captured it sees a switch away and back (A→B→A) that
     * [selectedAthleteId] alone would not.
     */
    final override val selectionEpoch: Long get() = reads.selectionEpoch
    final override val selectionChanges get() = reads.selectionChanges

    final override fun setCoached(coachedIds: List<String>) = reads.setCoached(coachedIds)

    final override fun select(athleteId: String) = reads.select(athleteId)

    final override val verificationPreferences: PreferencesServices = preferences
    final override val analysisOwnerId: String get() = ownerId
    final override val analysisSelectedAthleteId: StateFlow<String> get() = selectedAthleteId
    final override val analysisAthleteIds: List<String> get() = athleteIds

    /** Held from a folder-name check until that folder's POST, so no two athletes' writes create same-named folders. */
    final override val planOwnerFolderNames = Mutex()

    final override val looseCalendarWorkoutEdits: Boolean get() = policy.looseCalendarWorkoutEdits
    final override val looseCalendarWorkoutRecoveryRequired: Boolean get() = policy.looseCalendarWorkoutRecoveryRequired

    final override fun calendarEditLog(message: String) = log(message)

    final override fun acceptLog(message: String) = log(message)

    private val shownUnit = MutableStateFlow(displayUnit)

    /** Distances are shown in [unit] now, so an analysis from here on words and writes them in it. */
    fun showDistancesIn(unit: DistanceUnit) {
        shownUnit.value = unit
    }

    /**
     * The unit distances are shown in; a session opened without one ([displayUnit] null) waits until the app knows it,
     * the owner's own on intervals.icu until units are chosen on this device, so no analysis words or writes in another.
     */
    final override suspend fun analysisDistanceUnit(): DistanceUnit = shownUnit.filterNotNull().first()

    /** Whether the session was closed, by a log out or a key replace: a read cut off by it failed for that reason alone. */
    var closed = false
        private set

    /** This device's current instant. */
    fun now(): Instant = now.invoke()

    /** This device's date and time now, in its own zone. */
    fun deviceNow(): LocalDateTime = now().toLocalDateTime(deviceZone())

    /** Today on this device, for a caller with no athlete zone to go by. */
    fun deviceToday(): LocalDate = deviceNow().date

    /** The plan applied to [athleteId], by default the selected athlete. */
    suspend fun trainingPlan(athleteId: String = selectedAthleteId.value): TrainingPlanDto = reads.trainingPlan(athleteId)

    /** Today in the selected athlete's `/training-plan` timezone, or this device's when it is absent or invalid (AC 79). */
    suspend fun today(): LocalDate = today(trainingPlan())

    /** Today in [plan]'s timezone, or this device's when it is absent or invalid (AC 79). */
    fun today(plan: TrainingPlanDto): LocalDate = athleteDateAtOrFallback(plan.timezone, now(), deviceZone())

    /**
     * Today in [plan]'s timezone, null when it is absent or invalid, never this device's: what a delete is judged by, so a
     * coach in another zone never takes the athlete's today for tomorrow (REQUEST 13).
     */
    fun athleteToday(plan: TrainingPlanDto): LocalDate? = athleteDateAt(plan.timezone, now())

    final override fun analysisAthleteToday(plan: TrainingPlanDto): LocalDate? = athleteToday(plan)

    final override fun verificationToday(plan: TrainingPlanDto): LocalDate =
        if (policy.athleteZoneRequired) requireNotNull(athleteToday(plan)) { ATHLETE_ZONE_REQUIRED } else today(plan)

    final override suspend fun verificationTrainingPlan(athleteId: String): TrainingPlanDto = trainingPlan(athleteId)

    /**
     * The first day [athleteId]'s plan may be changed on [today], their own today: [today], or tomorrow once they have a
     * run dated today, whose planned workout then stays ([PlanRevision.firstChangeableDay], REQUEST 14).
     */
    suspend fun firstChangeableDay(
        today: LocalDate,
        athleteId: String,
    ): LocalDate = PlanRevision.firstChangeableDay(today, reads.activities(today, today, athleteId = athleteId))

    final override suspend fun planFirstChangeableDay(
        today: LocalDate,
        athleteId: String,
    ): LocalDate = firstChangeableDay(today, athleteId)

    final override suspend fun currentThresholdAnchor(athleteId: String): AnchorCandidate? = analysisCurrentThresholdAnchor(athleteId)

    /** The selected athlete's profile. */
    suspend fun athlete(): AthleteDto = reads.athlete()

    final override suspend fun analysisAthlete(): AthleteDto = athlete()

    final override suspend fun analysisActivities(
        oldest: LocalDate,
        newest: LocalDate,
        withIntervalsFor: Set<String>,
        athleteId: String,
    ): List<RunActivity> = reads.activities(oldest, newest, withIntervalsFor, athleteId)

    final override suspend fun analysisActivitiesBefore(
        from: LocalDate,
        today: LocalDate,
    ): List<RunActivity> = reads.activitiesBefore(from, today)

    final override suspend fun analysisWellness(
        oldest: LocalDate,
        newest: LocalDate,
    ): List<WellnessRecord> = reads.wellness(oldest, newest)

    final override suspend fun analysisEventsWithLookback(
        oldest: LocalDate,
        newest: LocalDate,
    ): List<CalendarEvent> = reads.eventsWithLookback(oldest, newest)

    final override suspend fun analysisInjuryEvents(
        oldest: LocalDate,
        newest: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = reads.injuryEvents(oldest, newest, athleteId)

    /** [athleteId]'s calendar events from [today] through [FUTURE_EVENT_YEARS] years on. */
    suspend fun futureEvents(
        today: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = reads.events(today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR), athleteId)

    final override suspend fun verificationFutureEvents(
        today: LocalDate,
        athleteId: String,
    ): List<CalendarEvent> = futureEvents(today, athleteId)

    /** The owner's workout library folders and plans; coached athletes' plans are written there too. */
    final override suspend fun ownerFolders(): List<FolderSnapshot> =
        reads.ownerFolders().let { folders ->
            if (policy.ownerScopedFolders) folders.map { if (it.athleteId == null) it.copy(athleteId = ownerId) else it } else folders
        }

    /** The workouts of the owner's folder [folderId], in creation order. */
    final override suspend fun folderWorkouts(folderId: Long): List<PlanWorkout> = reads.folderWorkouts(folderId)

    override fun close() {
        closed = true
        client.close()
    }
}
