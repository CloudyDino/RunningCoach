package com.runningcoach.testing

import com.runningcoach.app.BrowserPlanWriteRecovery
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.CreateMode
import com.runningcoach.app.CreateResult
import com.runningcoach.app.DtoMapping
import com.runningcoach.app.FolderToWrite
import com.runningcoach.app.PREFERENCES_CALL
import com.runningcoach.app.PlanWriteMatching
import com.runningcoach.app.PlanWriteRecovery
import com.runningcoach.app.PlanWriteSession
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.PreferencesServices
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.SafePlanWriteMatching
import com.runningcoach.app.WriteAccess
import com.runningcoach.app.browserPlanWriting
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteDto
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesAccess
import com.runningcoach.data.ScopedPreferencesAccess
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.upstream.AppliedPlan
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The production plan writer replacing [RUNNER]'s applied synthetic plan with a three-workout folder, applied from
 * [TODAY], through the browser journal: seven writes (folder, three workouts, apply and the two old workouts selected by
 * the replacement boundary removed). The review is the replace prompt the user confirmed. A fresh attempt with a write pending resumes
 * it, as **Check again** does. Unsafe variants wrap the [recovery], replace the [matching] or always [retry] unresolved
 * requests. The athlete's [day] can be moved on.
 */
internal class PlanReplacePath(
    private val recovery: ((BrowserWriteJournal, PlanWriteSession) -> PlanWriteRecovery)? = null,
    private val matching: PlanWriteMatching = SafePlanWriteMatching,
    private val retry: Boolean = false,
    private val selectionEpoch: Long? = null,
    val day: SyntheticDay = SyntheticDay(),
    private val replacementStartDate: LocalDate = TODAY,
) : WritePathUnderTest<ReplaceToken> {
    override val athleteId: String = RUNNER

    override suspend fun seed(harness: WriteHarness) {
        harness.seedPreferences(AppPreferences(ownerAthleteId = COACH))
    }

    override suspend fun review(tab: HarnessTab): ReplaceToken =
        ReplaceToken(
            PLAN_FOLDER,
            replacedEvents(tab.harness.upstream.state, replacementStartDate),
            replacementStartDate = replacementStartDate,
        )

    override suspend fun write(
        tab: HarnessTab,
        reviewed: ReplaceToken,
    ): WriteOutcome =
        withPlanWriter(tab) { writer ->
            val pending = writer.pendingWrites(RUNNER)
            val result =
                if (pending.isEmpty()) {
                    writer.write(folder(replacementStartDate), CreateMode.CREATE_AND_APPLY, RUNNER, reviewed, selectionEpoch)
                } else {
                    writer.resume(pending.single().id, retry)
                }
            outcome(result)
        }

    /** Runs [block] with this path's writer for [tab], mapping an escaping exception to BLOCKED as the UI would. */
    suspend fun withPlanWriter(
        tab: HarnessTab,
        block: suspend (PlanWriter) -> WriteOutcome,
    ): WriteOutcome {
        val client = IntervalsClient(tab.harness.engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        return try {
            block(writer(tab, client))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            WriteOutcome.BLOCKED
        } finally {
            client.close()
        }
    }

    fun writer(
        tab: HarnessTab,
        client: IntervalsClient,
        preferences: (ScopedPreferencesAccess) -> PreferencesAccess = { it },
    ): PlanWriter {
        val session = planSession(tab, client, day, preferences)
        val journal = BrowserWriteJournal(tab.harness.databaseName, COACH)
        return browserPlanWriting(session, recovery?.invoke(journal, session) ?: BrowserPlanWriteRecovery(journal), matching).writer
    }

    fun outcome(result: CreateResult): WriteOutcome =
        when (result) {
            is CreateResult.Success -> WriteOutcome.SUCCEEDED
            is CreateResult.NeedsReplaceConfirmation, is CreateResult.FolderExists -> WriteOutcome.STALE
            CreateResult.Busy -> WriteOutcome.BUSY
            is CreateResult.Failure ->
                when {
                    result.pendingWriteId != null -> WriteOutcome.UNCERTAIN
                    result.failedCall == PlanWriter.PREFLIGHT_CALL || result.failedCall == PREFERENCES_CALL -> WriteOutcome.BLOCKED
                    else -> WriteOutcome.FAILED
                }
        }

    /** Another client applies a different plan: the review's replace prompt no longer holds, and read-back differs. */
    override fun makeStale(
        state: UpstreamState,
        reviewed: ReplaceToken,
    ): UpstreamState = state.withAppliedPlan(RUNNER, AppliedPlan(OTHER_FOLDER, TODAY.toString()))

    override suspend fun verifySucceeded(
        harness: WriteHarness,
        reviewed: ReplaceToken,
    ) {
        val state = harness.upstream.state
        val created =
            state.folders[COACH]
                .orEmpty()
                .values
                .filter { it.name == FOLDER_NAME }
        assertEquals(1, created.size, "Expected exactly one new folder: $created")
        val folderId = created.single().id
        assertEquals(WORKOUTS.map { it.day to it.name }, state.workoutsOf(COACH, folderId).map { it.day to it.name })
        assertEquals(folderId, state.trainingPlans[RUNNER]?.folderId)
        val left = state.eventsOf(RUNNER).map { it.id }
        assertTrue(reviewed.eventIds.none { it in left }, "Replaced workouts remain: ${reviewed.eventIds intersect left.toSet()}")
        assertTrue(SyntheticIntervals.plannedEvents(harness.upstream, LocalDate(2026, 11, 30)).size == 3, "Past workouts changed")
        val record = harness.storedPreferences()?.plans?.get(folderId.toString())
        assertEquals(RUNNER, record?.athleteId)
        assertTrue(BrowserWriteJournal(harness.databaseName, COACH).pending().isEmpty())
    }

    override suspend fun verifyUncertainRecorded(
        harness: WriteHarness,
        reviewed: ReplaceToken,
    ) {
        val pending = storedPlanWrites(harness)
        assertEquals(listOf(RUNNER), pending.map { it.athleteId }, "The plan write is not recorded as pending")
        assertEquals(FOLDER_NAME, pending.single().folderName)
        assertRecordsEveryRequest(harness, pending.single())
    }

    companion object {
        const val FOLDER_NAME = "Synthetic replacement plan"

        /** Day offsets from [TODAY], a Monday, and so the folder start. */
        val WORKOUTS =
            listOf(
                FolderWorkout(1, TODAY.plus(1, DateTimeUnit.DAY), "Easy 6 km", "- 6km Z2 Pace"),
                FolderWorkout(3, TODAY.plus(3, DateTimeUnit.DAY), "Tempo 5 km", "- 5km Z3 Pace"),
                FolderWorkout(6, TODAY.plus(6, DateTimeUnit.DAY), "Long run 14 km", "- 14km Z2 Pace"),
            )

        /** The writes of one successful replace: folder, workouts, apply and the two replaced workouts removed. */
        const val WRITES = 7

        fun folder(startDate: LocalDate = TODAY): FolderToWrite =
            FolderToWrite(
                name = FOLDER_NAME,
                folderStart = mondayOnOrBefore(startDate),
                startDate = startDate,
                workouts = WORKOUTS.map { it.copy(date = mondayOnOrBefore(startDate).plus(it.day, DateTimeUnit.DAY)) },
                method = methodFor(MethodId.DANIELS),
                raceDate = null,
                record = { PlanRecord(folderId = it, ownerId = COACH, athleteId = RUNNER, method = MethodId.DANIELS.name) },
            )

        /** The applied plan's workout events on or after the Monday of the replacement-start week: what the prompt counted. */
        fun replacedEvents(
            state: UpstreamState,
            from: LocalDate = TODAY,
        ): List<Long> =
            state
                .eventsOf(RUNNER)
                .filter { it.planFolderId == PLAN_FOLDER && it.startDateLocal.take(10) >= "${mondayOnOrBefore(from)}" }
                .map { it.id }

        /**
         * A plan-writing session for [tab] on [client] on the athlete's [day], with the browser's safety history as
         * [preferences] gives it.
         */
        fun planSession(
            tab: HarnessTab,
            client: IntervalsClient,
            day: SyntheticDay = SyntheticDay(),
            preferences: (ScopedPreferencesAccess) -> PreferencesAccess = { it },
        ): PlanWriteSession {
            val access = preferences(BrowserPreferencesAccess(BrowserPreferencesStore(tab.harness.databaseName), COACH))
            return object : PlanWriteSession {
                override val client = client
                override val writes: WriteAccess = BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard)
                override val planOwnerFolderNames = Mutex()
                override val analysisOwnerId = COACH
                override val analysisSelectedAthleteId = MutableStateFlow(RUNNER)
                override val selectedAthleteId = analysisSelectedAthleteId
                override val selectionEpoch = 0L
                override val analysisAthleteIds = listOf(COACH, RUNNER)
                override val verificationPreferences =
                    object : PreferencesServices {
                        override val preferences = access
                    }

                override suspend fun verificationTrainingPlan(athleteId: String) = client.getTrainingPlan(athleteId)

                override fun verificationToday(plan: TrainingPlanDto) = day.today

                override fun analysisAthleteToday(plan: TrainingPlanDto) = day.today.takeIf { plan.timezone != null }

                override suspend fun planFirstChangeableDay(
                    today: LocalDate,
                    athleteId: String,
                ) = if (day.ranToday && today == day.today) today.plus(1, DateTimeUnit.DAY) else today

                override suspend fun ownerFolders() = client.getFolders(COACH).map(DtoMapping::folder)

                override suspend fun folderWorkouts(folderId: Long) = client.getWorkouts(COACH, folderId).map(DtoMapping::workout)

                override suspend fun verificationFutureEvents(
                    today: LocalDate,
                    athleteId: String,
                ): List<CalendarEvent> = client.getEvents(athleteId, today, today.plus(10, DateTimeUnit.YEAR)).map(DtoMapping::event)

                override suspend fun analysisAthlete(): AthleteDto = client.getAthlete(RUNNER)

                override suspend fun analysisActivities(
                    oldest: LocalDate,
                    newest: LocalDate,
                    withIntervalsFor: Set<String>,
                    athleteId: String,
                ): List<RunActivity> {
                    val activities = client.getActivities(athleteId, oldest, newest)
                    val detailIds = activities.map { it.id }.filter { it in withIntervalsFor }
                    val details =
                        if (detailIds.isEmpty()) {
                            emptyMap()
                        } else {
                            client
                                .getActivityDetails(
                                    athleteId,
                                    detailIds,
                                ).associateBy { it.id }
                        }
                    return activities.map { DtoMapping.activity(it, details[it.id]) }
                }

                override suspend fun analysisActivitiesBefore(
                    from: LocalDate,
                    today: LocalDate,
                ): List<RunActivity> =
                    analysisActivities(
                        mondayOnOrBefore(today).minus(Analytics.ESTABLISHED_LOOKBACK_WEEKS, DateTimeUnit.WEEK),
                        from.minus(1, DateTimeUnit.DAY),
                    ).filter { it.startDateLocal.date < from }

                override suspend fun analysisWellness(
                    oldest: LocalDate,
                    newest: LocalDate,
                ): List<WellnessRecord> = client.getWellness(RUNNER, oldest, newest).map(DtoMapping::wellness)

                override suspend fun analysisEventsWithLookback(
                    oldest: LocalDate,
                    newest: LocalDate,
                ): List<CalendarEvent> =
                    client.getEvents(RUNNER, oldest.minus(EventSpans.READ_LOOKBACK_DAYS, DateTimeUnit.DAY), newest).map(DtoMapping::event)

                override suspend fun analysisInjuryEvents(
                    oldest: LocalDate,
                    newest: LocalDate,
                    athleteId: String,
                ): List<CalendarEvent> = client.getEvents(athleteId, oldest, newest, setOf("INJURED", "SICK")).map(DtoMapping::event)
            }
        }
    }
}
