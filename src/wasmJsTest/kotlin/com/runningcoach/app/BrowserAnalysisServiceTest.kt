package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BrowserAnalysisServiceTest {
    @Test
    fun analysisReadsSyntheticAthleteAndPersistsAnExplicitMethod() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH, athleteNames = mapOf(COACH to "Coach", RUNNER to "Runner")))
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                var sharedPlan = false
                var foreignOwnedFolder = false
                var missingAthleteIdFolder = false
                val session =
                    object : PlanWriteSession, ThresholdSession, AcceptSession {
                        override val client = client
                        override val writes: WriteAccess = BrowserWriteCoordinator(COACH)
                        override val planOwnerFolderNames = Mutex()
                        override val analysisOwnerId = COACH
                        override val analysisSelectedAthleteId = MutableStateFlow(RUNNER)
                        override val selectedAthleteId = analysisSelectedAthleteId
                        override val selectionEpoch = 0L
                        override val analysisAthleteIds = listOf(COACH, RUNNER)

                        override fun acceptLog(message: String) = Unit

                        override val verificationPreferences =
                            object : PreferencesServices {
                                override val preferences = preferences
                            }

                        override suspend fun verificationTrainingPlan(athleteId: String) =
                            client.getTrainingPlan(if (sharedPlan && athleteId == COACH) RUNNER else athleteId)

                        override fun verificationToday(plan: TrainingPlanDto) = TODAY

                        override fun analysisAthleteToday(plan: TrainingPlanDto) = TODAY

                        override suspend fun planFirstChangeableDay(
                            today: LocalDate,
                            athleteId: String,
                        ) = today

                        override suspend fun currentThresholdAnchor(athleteId: String) = analysisCurrentThresholdAnchor(athleteId)

                        override suspend fun ownerFolders() =
                            client.getFolders(COACH).map(DtoMapping::folder).map {
                                when {
                                    foreignOwnedFolder && it.id == PLAN_FOLDER -> it.copy(athleteId = RUNNER)
                                    missingAthleteIdFolder && it.id == PLAN_FOLDER -> it.copy(athleteId = null)
                                    else -> it
                                }
                            }

                        override suspend fun folderWorkouts(folderId: Long) = client.getWorkouts(COACH, folderId).map(DtoMapping::workout)

                        override suspend fun verificationFutureEvents(
                            today: LocalDate,
                            athleteId: String,
                        ): List<CalendarEvent> = emptyList()

                        override suspend fun analysisAthlete() = client.getAthlete(RUNNER)

                        override suspend fun analysisActivities(
                            oldest: LocalDate,
                            newest: LocalDate,
                            withIntervalsFor: Set<String>,
                            athleteId: String,
                        ) = client.getActivities(athleteId, oldest, newest).let { activities ->
                            val details =
                                client
                                    .getActivityDetails(athleteId, activities.map { it.id }.filter { it in withIntervalsFor })
                                    .associateBy { it.id }
                            activities.map { DtoMapping.activity(it, details[it.id]) }
                        }

                        override suspend fun analysisActivitiesBefore(
                            from: LocalDate,
                            today: LocalDate,
                        ) = analysisActivities(
                            mondayOnOrBefore(today).minus(Analytics.ESTABLISHED_LOOKBACK_WEEKS, DateTimeUnit.WEEK),
                            from.minus(1, DateTimeUnit.DAY),
                        )

                        override suspend fun analysisWellness(
                            oldest: LocalDate,
                            newest: LocalDate,
                        ) = client.getWellness(RUNNER, oldest, newest).map(DtoMapping::wellness)

                        override suspend fun analysisEventsWithLookback(
                            oldest: LocalDate,
                            newest: LocalDate,
                        ) = client
                            .getEvents(RUNNER, oldest.minus(EventSpans.READ_LOOKBACK_DAYS, DateTimeUnit.DAY), newest)
                            .map(DtoMapping::event)

                        override suspend fun analysisInjuryEvents(
                            oldest: LocalDate,
                            newest: LocalDate,
                            athleteId: String,
                        ) = client.getEvents(athleteId, oldest, newest, setOf("INJURED", "SICK")).map(DtoMapping::event)
                    }
                try {
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val independent =
                        BrowserScopedWriteIntent(
                            "other-athlete",
                            "synthetic",
                            listOf(BrowserPreferenceResources.athlete(COACH)),
                            "synthetic",
                        )
                    assertTrue(journal.begin(independent))
                    val result = AnalysisService(session).analyse(null, MethodId.DANIELS)
                    assertEquals(TODAY, result.today)
                    assertEquals(PLAN_FOLDER, result.folderId)
                    assertTrue(result.methodKnown)
                    val context = assertNotNull(result.accept)
                    assertEquals("a15", session.analysisCurrentThresholdAnchor(RUNNER)?.activityId)
                    val read = assertNotNull(session.sharedPlanRead(PLAN_FOLDER, RUNNER))
                    assertEquals(TODAY, read.today)
                    assertTrue(read.applied)
                    assertEquals(RUNNER, read.record?.athleteId)
                    assertEquals(mapOf(RUNNER to "Runner"), read.names)
                    assertNotNull(session.analysedFolder(context, RUNNER))
                    val verification = VerificationRunner(session)
                    val verify: suspend () -> Unit = {
                        assertTrue(
                            verification
                                .run(
                                    PLAN_FOLDER,
                                    context.expectedWorkoutCount,
                                    context.method,
                                    context.raceDate,
                                    VerificationScope.AfterCreate,
                                    RUNNER,
                                ).checks
                                .isNotEmpty(),
                        )
                    }
                    verify()
                    AnalysisService(session).realignable(RUNNER)
                    assertNotNull(PlanWriter(session, verification).replacePrompt(RUNNER))
                    assertEquals(listOf(independent), journal.pending())
                    assertTrue(journal.finish(independent))
                    sharedPlan = true
                    assertEquals("Coach", assertNotNull(session.sharedPlanRead(PLAN_FOLDER, RUNNER)).names[COACH])
                    assertTrue(journal.begin(independent))
                    assertFailsWith<PreferencesException> { session.sharedPlanRead(PLAN_FOLDER, RUNNER) }
                    assertTrue(journal.finish(independent))
                    sharedPlan = false
                    val conflicting =
                        BrowserScopedWriteIntent(
                            "same-plan",
                            "synthetic",
                            listOf(WriteReservations.libraryWorkout(COACH, PLAN_FOLDER, 5001)),
                            "synthetic",
                        )
                    assertTrue(journal.begin(conflicting))
                    assertFailsWith<PreferencesException> { session.sharedPlanRead(PLAN_FOLDER, RUNNER) }
                    assertFailsWith<PreferencesException> { AnalysisService(session).analyse(null, null) }
                    assertFailsWith<PreferencesException> { session.analysedFolder(context, RUNNER) }
                    assertFailsWith<PreferencesException> { verify() }
                    assertFailsWith<PreferencesException> { AnalysisService(session).realignable(RUNNER) }
                    assertFailsWith<PreferencesException> { PlanWriter(session, verification).replacePrompt(RUNNER) }
                    assertTrue(journal.finish(conflicting))
                    val planPreference =
                        BrowserScopedWriteIntent(
                            "same-plan-preferences",
                            "synthetic",
                            listOf(BrowserPreferenceResources.plan("$PLAN_FOLDER")),
                            "synthetic",
                        )
                    assertTrue(journal.begin(planPreference))
                    assertFailsWith<PreferencesException> { AnalysisService(session).analyse(null, null) }
                    assertFailsWith<PreferencesException> { session.analysedFolder(context, RUNNER) }
                    assertFailsWith<PreferencesException> { verify() }
                    assertFailsWith<PreferencesException> { AnalysisService(session).realignable(RUNNER) }
                    assertFailsWith<PreferencesException> { PlanWriter(session, verification).replacePrompt(RUNNER) }
                    assertTrue(journal.finish(planPreference))
                    val athleteConflict =
                        BrowserScopedWriteIntent(
                            "same-athlete",
                            "synthetic",
                            listOf(BrowserPreferenceResources.athlete(RUNNER)),
                            "synthetic",
                        )
                    assertTrue(journal.begin(athleteConflict))
                    assertFailsWith<PreferencesException> { AnalysisService(session).analyse(null, null) }
                    assertFailsWith<PreferencesException> { session.sharedPlanRead(PLAN_FOLDER, RUNNER) }
                    assertFailsWith<PreferencesException> { session.analysedFolder(context, RUNNER) }
                    assertFailsWith<PreferencesException> { verify() }
                    assertFailsWith<PreferencesException> { AnalysisService(session).realignable(RUNNER) }
                    assertFailsWith<PreferencesException> { PlanWriter(session, verification).replacePrompt(RUNNER) }
                    assertFailsWith<PreferencesException> { session.analysisCurrentThresholdAnchor(RUNNER) }
                    assertTrue(journal.finish(athleteConflict))
                    val outside =
                        BrowserScopedWriteIntent(
                            "outside-window",
                            "synthetic",
                            listOf(
                                WriteReservations.availabilitySpan(
                                    RUNNER,
                                    TODAY.plus(5000, DateTimeUnit.DAY),
                                    TODAY.plus(5001, DateTimeUnit.DAY),
                                ),
                            ),
                            "synthetic",
                        )
                    assertTrue(journal.begin(outside))
                    AnalysisService(session).analyse(null, null)
                    assertNotNull(session.analysedFolder(context, RUNNER))
                    assertTrue(journal.finish(outside))
                    val oldReport =
                        BrowserScopedWriteIntent(
                            "old-injury-report-window",
                            "synthetic",
                            listOf(
                                WriteReservations.availabilitySpan(
                                    RUNNER,
                                    TODAY.minus(3000, DateTimeUnit.DAY),
                                    TODAY.minus(2999, DateTimeUnit.DAY),
                                ),
                            ),
                            "synthetic",
                        )
                    assertTrue(journal.begin(oldReport))
                    assertFailsWith<PreferencesException> { AnalysisService(session).analyse(null, null) }
                    assertTrue(journal.finish(oldReport))
                    val away =
                        BrowserScopedWriteIntent(
                            "away-in-window",
                            "synthetic",
                            listOf(
                                WriteReservations.availabilitySpan(
                                    RUNNER,
                                    TODAY.minus(100, DateTimeUnit.DAY),
                                    TODAY.minus(99, DateTimeUnit.DAY),
                                ),
                            ),
                            "synthetic",
                        )
                    assertTrue(journal.begin(away))
                    assertFailsWith<PreferencesException> { AnalysisService(session).analyse(null, null) }
                    assertFailsWith<PreferencesException> { session.analysedFolder(context, RUNNER) }
                    assertTrue(journal.finish(away))
                    val otherAway =
                        BrowserScopedWriteIntent(
                            "other-away",
                            "synthetic",
                            listOf(WriteReservations.availabilitySpan(COACH, TODAY, TODAY)),
                            "synthetic",
                        )
                    assertTrue(journal.begin(otherAway))
                    AnalysisService(session).analyse(null, null)
                    assertNotNull(session.analysedFolder(context, RUNNER))
                    assertTrue(journal.finish(otherAway))
                    assertEquals(
                        MethodId.DANIELS.name,
                        preferences
                            .load()
                            .plans
                            .getValue(PLAN_FOLDER.toString())
                            .method,
                    )
                    foreignOwnedFolder = true
                    assertEquals(null, session.analysedFolder(context, RUNNER), "Accept trusted a folder owned by another athlete")
                    assertEquals(null, session.sharedPlanRead(PLAN_FOLDER, RUNNER), "Move trusted a folder owned by another athlete")
                    foreignOwnedFolder = false
                    missingAthleteIdFolder = true
                    assertEquals(null, session.analysedFolder(context, RUNNER), "Accept trusted a folder without an owner")
                    assertEquals(null, session.sharedPlanRead(PLAN_FOLDER, RUNNER), "Move trusted a folder without an owner")
                    assertTrue(upstream.writes().isEmpty())
                    val anchor = assertNotNull(session.analysisCurrentThresholdAnchor(RUNNER))
                    val unrelated =
                        BrowserScopedWriteIntent("other", "display", listOf(BrowserPreferenceResources.DISPLAY), "synthetic")
                    assertTrue(journal.begin(unrelated))
                    val action = SuggestionAction.WriteThreshold(RUN_SETTINGS + 1, 450.0, anchor, METERS_PER_MILE / 4.0)
                    val thresholdResult = ThresholdWriter(session, BrowserThresholdRecovery(journal)).write(RUNNER, action)
                    assertTrue(thresholdResult is AcceptResult.Success)
                    assertEquals(1, upstream.landedWrites().size)
                    assertEquals(listOf(unrelated), journal.pending())
                    assertTrue(journal.finish(unrelated))
                    var preflightCalled = false
                    val folder =
                        FolderToWrite(
                            name = "Synthetic plan",
                            folderStart = TODAY,
                            startDate = TODAY,
                            workouts = emptyList(),
                            method = methodFor(MethodId.DANIELS),
                            raceDate = null,
                            record = { error("No record should be created") },
                            preflight = {
                                preflightCalled = true
                                null
                            },
                        )
                    val before = upstream.requests.size
                    val refused =
                        assertIs<CreateResult.Failure>(
                            PlanWriter(session, VerificationRunner(session)).write(folder, CreateMode.CREATE_ONLY, RUNNER),
                        )
                    assertEquals(PlanWriter.BROWSER_WRITE_RECOVERY, refused.message)
                    assertEquals(before, upstream.requests.size)
                    assertTrue(!preflightCalled)
                    val suggestion =
                        Suggestion(
                            ruleId = "synthetic",
                            reason = "Synthetic suggestion",
                            citation = "Synthetic",
                            targetWorkoutId = 1,
                            targetDate = TODAY,
                            groupId = null,
                            writable = true,
                            before = WorkoutSnapshot("Before", null, "Before"),
                            after = WorkoutSnapshot("After", null, "After"),
                            currentValue = null,
                            proposedValue = null,
                            fingerprint = "synthetic",
                        )
                    val accept =
                        assertIs<AcceptResult.NotWritable>(
                            AcceptService(session, VerificationRunner(session)).accept(suggestion, assertNotNull(result.accept), RUNNER),
                        )
                    assertEquals(AcceptService.BROWSER_WRITE_RECOVERY, accept.reason)
                    assertEquals(before, upstream.requests.size)
                } finally {
                    client.close()
                }
            }
        }
}
