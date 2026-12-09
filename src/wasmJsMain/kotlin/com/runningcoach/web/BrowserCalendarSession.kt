package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.CalendarEditSession
import com.runningcoach.app.FUTURE_EVENT_YEARS
import com.runningcoach.app.PlanWriteSession
import com.runningcoach.app.PreferencesServices
import com.runningcoach.app.ThresholdSession
import com.runningcoach.app.analysisCurrentThresholdAnchor
import com.runningcoach.app.athleteDateAt
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.PlanRevision
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Calendar editing uses the same account selection, guarded writes and durable preferences as the browser session;
 * the app passes the session's own write gate as [writes].
 */
internal class BrowserCalendarSession(
    override val client: IntervalsClient,
    private val reads: AthleteReads,
    store: BrowserPreferencesStore,
    private val now: () -> Instant = { Clock.System.now() },
    override val writes: BrowserWriteCoordinator = BrowserWriteCoordinator(reads.ownerId),
) : CalendarEditSession,
    PlanWriteSession,
    ThresholdSession {
    override val ownerId get() = reads.ownerId
    override val looseCalendarWorkoutEdits = true
    override val looseCalendarWorkoutRecoveryRequired = true
    override val analysisOwnerId get() = ownerId
    override val selectedAthleteId get() = reads.selectedAthleteId
    override val analysisSelectedAthleteId get() = selectedAthleteId
    override val analysisAthleteIds get() = reads.athleteIds
    override val selectionEpoch get() = reads.selectionEpoch
    override val planOwnerFolderNames = Mutex()
    override val verificationPreferences =
        object : PreferencesServices {
            override val preferences = BrowserPreferencesAccess(store, ownerId)
        }

    override fun calendarEditLog(message: String) = Unit

    override suspend fun currentThresholdAnchor(athleteId: String) = analysisCurrentThresholdAnchor(athleteId)

    override suspend fun currentThresholdAnchor(
        athleteId: String,
        planFolderId: Long?,
    ) = analysisCurrentThresholdAnchor(athleteId, planFolderId)

    override suspend fun verificationTrainingPlan(athleteId: String) = reads.trainingPlan(athleteId)

    override fun analysisAthleteToday(plan: TrainingPlanDto) = athleteDateAt(plan.timezone, now())

    override fun verificationToday(plan: TrainingPlanDto): LocalDate =
        requireNotNull(analysisAthleteToday(plan)) { "Set your time zone in intervals.icu before editing." }

    override suspend fun planFirstChangeableDay(
        today: LocalDate,
        athleteId: String,
    ): LocalDate = PlanRevision.firstChangeableDay(today, analysisActivities(today, today, athleteId = athleteId))

    override suspend fun ownerFolders() = reads.ownerFolders()

    override suspend fun folderWorkouts(folderId: Long) = reads.folderWorkouts(folderId)

    override suspend fun verificationFutureEvents(
        today: LocalDate,
        athleteId: String,
    ) = reads.events(today, today.plus(FUTURE_EVENT_YEARS, DateTimeUnit.YEAR), athleteId)

    override suspend fun analysisAthlete() = reads.athlete()

    override suspend fun analysisActivities(
        oldest: LocalDate,
        newest: LocalDate,
        withIntervalsFor: Set<String>,
        athleteId: String,
    ) = reads.activities(oldest, newest, withIntervalsFor, athleteId)

    override suspend fun analysisActivitiesBefore(
        from: LocalDate,
        today: LocalDate,
    ) = reads.activitiesBefore(from, today)

    override suspend fun analysisWellness(
        oldest: LocalDate,
        newest: LocalDate,
    ) = reads.wellness(oldest, newest)

    override suspend fun analysisEventsWithLookback(
        oldest: LocalDate,
        newest: LocalDate,
    ) = reads.eventsWithLookback(oldest, newest)

    override suspend fun analysisInjuryEvents(
        oldest: LocalDate,
        newest: LocalDate,
    ) = reads.injuryEvents(oldest, newest)
}
