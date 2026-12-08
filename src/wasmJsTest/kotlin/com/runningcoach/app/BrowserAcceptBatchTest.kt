package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WeekEdit
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.ACCEPT_AFTER
import com.runningcoach.testing.ACCEPT_DATE
import com.runningcoach.testing.AcceptReview
import com.runningcoach.testing.EDITED_DEVIATION
import com.runningcoach.testing.EDITED_WORKOUT
import com.runningcoach.testing.KEPT_DEVIATION
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.acceptPreferences
import com.runningcoach.testing.acceptReview
import com.runningcoach.testing.acceptSession
import com.runningcoach.testing.acceptUpstream
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.withWriteHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BrowserAcceptBatchTest {
    @Test
    fun aPlanWeekJournalsAndWritesEveryWorkoutAndLinkedEventBeforeFinishing() =
        runHarnessTest {
            withBatchAccept { service, review, journal, _, _ ->
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        UpstreamBehavior {
                            assertEquals(
                                4,
                                BrowserAcceptBatchRecovery(journal)
                                    .pending(RUNNER)
                                    .single()
                                    .writes.size,
                            )
                            proceed()
                        },
                )
                val outcome = service.accept(week(review), review.ctx, RUNNER)
                val result = assertIs<AcceptResult.Success>(outcome, "$outcome")

                assertEquals(4, result.written.size)
                assertEquals(4, upstream.writes().size)
                assertTrue(journal.pending().isEmpty())
                val record = checkNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")
                assertTrue(record.acceptedDeviations.none { it.workoutId == EDITED_WORKOUT })
            }
        }

    @Test
    fun aCalendarWorkoutAcceptWritesOnlyItsUnplannedEvent() =
        runHarnessTest {
            withBatchAccept { service, _, journal, reviewSession, _ ->
                val check = checkNotNull(AnalysisService(reviewSession).analyse(PLAN_FOLDER, null).calendar)
                val suggestion = calendarEdit()

                val outcome = service.acceptCalendar(suggestion, check, RUNNER)
                val result = assertIs<AcceptResult.Success>(outcome, "$outcome")

                assertEquals(
                    "calendar-read-back",
                    result.report.checks
                        .single()
                        .name,
                )
                assertEquals(listOf("/athlete/$RUNNER/events/7001"), upstream.writes().map { it.route })
                assertTrue(journal.pending().isEmpty())
            }
        }

    @Test
    fun aLandedCalendarPutWithLostResponseSettlesAfterReloadAndCheckAgain() =
        runHarnessTest {
            withBatchAccept { service, _, journal, reviewSession, acceptingSession ->
                val check = checkNotNull(AnalysisService(reviewSession).analyse(PLAN_FOLDER, null).calendar)
                upstream.script(ANY_WRITE, behavior = Faults.landThenFail(503))
                upstream.script(
                    "GET",
                    route = "/athlete/$RUNNER/events.*",
                    skip = 2,
                    times = 10,
                    behavior = Faults.serverError(503),
                )

                val outcome = service.acceptCalendar(calendarEdit(), check, RUNNER)
                val trace = upstream.exchanges.joinToString { "${it.request.method} ${it.request.route}=${it.status}" }
                val result = assertIs<AcceptResult.Failure>(outcome, "$outcome; $trace")
                assertTrue(result.pending)
                assertEquals(1, journal.pending().size)
                assertEquals(1, upstream.writes().size)
                upstream.clearScripts()

                val reloaded = service(acceptingSession, journal)
                assertEquals(listOf(PendingEditResult.Settled), reloaded.reconcileAcceptBatches())
                assertTrue(journal.pending().isEmpty())
                assertEquals(1, upstream.writes().size, "Check again must not resend the PUT")
            }
        }

    @Test
    fun aPartialCalendarWeekRemainsPendingUntilExplicitReleaseAndIsNeverResent() =
        runHarnessTest {
            withBatchAccept { service, _, journal, reviewSession, _ ->
                val check = checkNotNull(AnalysisService(reviewSession).analyse(PLAN_FOLDER, null).calendar)
                upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))

                val result = assertIs<AcceptResult.Failure>(service.acceptCalendar(calendarWeek(), check, RUNNER))
                assertTrue(result.pending)
                assertEquals(2, upstream.writes().size)
                val pending = assertNotNull(service.pendingAcceptBatches().let { (it as PendingEdits.Listed).pending.singleOrNull() })

                upstream.clearScripts()
                assertEquals(
                    listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)),
                    service.reconcileAcceptBatches(),
                )
                assertEquals(2, upstream.writes().size, "Read-only reconciliation must not resend either PUT")
                val released = assertIs<PendingEditResult.Checked>(service.confirmCheckedAcceptBatch(pending.id))
                assertTrue(CHECKED_CALENDAR_EDIT in released.message)
                assertTrue(journal.pending().isEmpty())
                assertEquals(2, upstream.writes().size, "Explicit release must not send a compensating PUT")
            }
        }

    @Test
    fun aPartialAppliedPlanWeekCheckAgainReleasesOnlyDeviationsForWrittenWorkouts() =
        runHarnessTest {
            val secondDeviation = EDITED_DEVIATION.copy(workoutId = 5_005L)
            withBatchAccept(extraDeviations = listOf(secondDeviation)) { service, review, journal, _, _ ->
                upstream.script(ANY_WRITE, skip = 2, times = Int.MAX_VALUE, behavior = Faults.serverError(500))

                val failed = assertIs<AcceptResult.Failure>(service.accept(week(review), review.ctx, RUNNER))
                assertTrue(failed.pending)
                assertEquals(2, failed.written.size)
                assertEquals(1, failed.uncertain.size)
                val pending = assertNotNull((service.pendingAcceptBatches() as PendingEdits.Listed).pending.singleOrNull())
                assertEquals(2, pending.completedWrites)
                assertEquals(2, pending.inFlightWrite)

                upstream.clearScripts()
                assertEquals(
                    listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)),
                    service.reconcileAcceptBatches(),
                )
                val released = assertIs<PendingEditResult.Checked>(service.confirmCheckedAcceptBatch(pending.id))
                assertTrue(CHECKED_CALENDAR_EDIT in released.message)
                assertTrue(journal.pending().isEmpty())
                assertEquals(
                    setOf(secondDeviation, KEPT_DEVIATION),
                    checkNotNull(storedPreferences())
                        .plans
                        .getValue("$PLAN_FOLDER")
                        .acceptedDeviations
                        .toSet(),
                    "Only deviations belonging to the workout written before the partial failure should be dropped",
                )
                assertEquals(3, upstream.writes().size, "Check again and release must not resend a PUT")
            }
        }

    @Test
    fun anInFlightAppliedPlanWeekCanBeReloadedAndCheckedWithoutResending() =
        runHarnessTest {
            withBatchAccept { service, review, journal, _, acceptingSession ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))

                coroutineScope {
                    val running = launch { service.accept(week(review), review.ctx, RUNNER) }
                    entered.await()
                    val pending = BrowserAcceptBatchRecovery(journal).pending(RUNNER).single()
                    assertEquals(0, pending.inFlightWrite)
                    running.cancelAndJoin()

                    upstream.clearScripts()
                    val writesBeforeCheck = upstream.writes().size
                    val reloaded = service(acceptingSession, journal)
                    val unresolved = assertIs<PendingEditResult.Unresolved>(reloaded.reconcileAcceptBatches().single())
                    assertEquals(pending.id, unresolved.id)
                    assertIs<PendingEditResult.Checked>(reloaded.confirmCheckedAcceptBatch(pending.id))
                    assertTrue(journal.pending().isEmpty())
                    assertEquals(writesBeforeCheck, upstream.writes().size, "Recovery must not resend an in-flight PUT")
                    assertEquals(
                        listOf(EDITED_DEVIATION, KEPT_DEVIATION),
                        checkNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER").acceptedDeviations,
                        "A request that did not land must not drop deviations",
                    )
                }
            }
        }

    @Test
    fun anInFlightPlanWorkoutReadBackFailureDropsOnlyThatWorkoutsDeviation() =
        runHarnessTest {
            withBatchAccept { service, review, journal, _, _ ->
                upstream.script(
                    "GET",
                    route = "/athlete/$COACH/workouts.*",
                    times = Int.MAX_VALUE,
                    behavior =
                        UpstreamBehavior {
                            if (upstream.writes().size == 1) {
                                FakeIntervalsUpstream.error(503)
                            } else {
                                proceed()
                            }
                        },
                )

                val failed = assertIs<AcceptResult.Failure>(service.accept(week(review), review.ctx, RUNNER))

                assertTrue(failed.pending)
                assertTrue(failed.written.isEmpty())
                assertEquals(listOf(WrittenObject(WrittenObject.WORKOUT, "$EDITED_WORKOUT")), failed.uncertain)
                assertEquals(1, upstream.writes().size)
                val pending = BrowserAcceptBatchRecovery(journal).pending(RUNNER).single()
                val preferences =
                    BrowserAcceptBatchRecovery(journal).withPending(pending) {
                        BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                            .loadScoped(setOf(BrowserPreferenceResources.plan("$PLAN_FOLDER")))
                    }
                assertEquals(
                    listOf(KEPT_DEVIATION),
                    preferences.plans.getValue("$PLAN_FOLDER").acceptedDeviations,
                    "The in-flight workout's deviations should be dropped; later workouts' deviations should remain",
                )
            }
        }

    @Test
    fun aFinalReadBackFailureReportsWrittenObjectsAndDropsOnlyTheirDeviations() =
        runHarnessTest {
            withBatchAccept { service, review, journal, _, _ ->
                upstream.script(
                    "GET",
                    route = "/athlete/$COACH/workouts.*",
                    times = Int.MAX_VALUE,
                    behavior =
                        UpstreamBehavior {
                            if (upstream.writes().size == 4) {
                                FakeIntervalsUpstream.error(503)
                            } else {
                                proceed()
                            }
                        },
                )

                val failed = assertIs<AcceptResult.Failure>(service.accept(week(review), review.ctx, RUNNER))

                assertTrue(failed.pending)
                assertEquals(4, failed.written.size)
                assertTrue(failed.uncertain.isEmpty())
                assertEquals(4, upstream.writes().size)
                assertEquals(1, journal.pending().size)
                val pending = BrowserAcceptBatchRecovery(journal).pending(RUNNER).single()
                val preferences =
                    BrowserAcceptBatchRecovery(journal).withPending(pending) {
                        BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                            .loadScoped(setOf(BrowserPreferenceResources.plan("$PLAN_FOLDER")))
                    }
                assertEquals(
                    emptyList(),
                    preferences.plans.getValue("$PLAN_FOLDER").acceptedDeviations,
                    "The unverified week workouts should drop their own deviations immediately",
                )
            }
        }

    @Test
    fun aPreWriteFailureIsAutomaticallyReleasedWhenEverythingStillReadsAsBefore() =
        runHarnessTest {
            withBatchAccept { service, review, journal, _, _ ->
                upstream.script(
                    "GET",
                    route = "/athlete/$COACH/workouts.*",
                    skip = 1,
                    times = Int.MAX_VALUE,
                    behavior = Faults.serverError(503),
                )

                val failed = assertIs<AcceptResult.Failure>(service.accept(week(review), review.ctx, RUNNER))
                assertTrue(failed.pending)
                assertTrue(upstream.writes().isEmpty())
                val pending = assertNotNull((service.pendingAcceptBatches() as PendingEdits.Listed).pending.singleOrNull())

                upstream.clearScripts()
                assertEquals(listOf(PendingEditResult.Released), service.reconcileAcceptBatches())
                assertTrue(journal.pending().isEmpty())
                assertEquals(0, upstream.writes().size)
                assertTrue(pending.writes.isNotEmpty())
            }
        }

    @Test
    fun batchRecoveryAllowsMultipleEventsOnTheSameDate() =
        runHarnessTest {
            withBatchAccept { _, _, journal, _, _ ->
                val date = LocalDate(2026, 12, 9)
                val sameDay = calendarBatch(date).copy(eventIds = listOf(7001, 7002), dates = listOf(date, date))
                val pending = assertNotNull(BrowserAcceptBatchRecovery(journal).begin(sameDay))
                assertTrue(BrowserAcceptBatchRecovery(journal).finish(pending))
            }
        }

    @Test
    fun batchReservationsConflictSymmetricallyWithRelatedBrowserWrites() =
        runHarnessTest {
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val journal = BrowserWriteJournal(databaseName, COACH)
                val recovery = BrowserAcceptBatchRecovery(journal)
                val date = LocalDate(2026, 12, 9)
                val resources =
                    listOf(
                        WriteReservations.libraryWorkout(COACH, PLAN_FOLDER, EDITED_WORKOUT),
                        WriteReservations.calendarEvent(RUNNER, 7001),
                        WriteReservations.availabilitySpan(RUNNER, date, date),
                        BrowserPreferenceResources.athlete(RUNNER),
                        WriteReservations.libraryFolder(COACH, PLAN_FOLDER),
                        WriteReservations.plan(COACH, PLAN_FOLDER),
                    )

                resources.forEachIndexed { index, resource ->
                    val existing = BrowserScopedWriteIntent("other-$index", "other", listOf(resource), "synthetic")
                    assertTrue(journal.begin(existing), "Could not set up conflict $index")
                    assertEquals(null, recovery.begin(calendarBatch(date)), "Batch did not conflict with existing write $index")
                    assertTrue(journal.finish(existing))

                    val batch = assertNotNull(recovery.begin(calendarBatch(date)))
                    val reverse = BrowserScopedWriteIntent("reverse-$index", "other", listOf(resource), "synthetic")
                    assertEquals(false, journal.begin(reverse), "Existing write did not conflict with batch $index")
                    assertTrue(recovery.finish(batch))
                }
            }
        }

    @Test
    fun changingAthleteSelectionMidBatchStopsBeforeTheNextPutAndKeepsRecovery() =
        runHarnessTest {
            withBatchAccept { _, review, journal, _, acceptingSession ->
                var epoch = 0L
                val selected = MutableStateFlow(RUNNER)
                val changedSelection =
                    object : AcceptSession by acceptingSession {
                        override val selectedAthleteId = selected
                        override val selectionEpoch: Long get() = epoch
                    }
                val service = browserAcceptService(changedSelection, journal)
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        UpstreamBehavior {
                            proceed().also {
                                selected.value = "i900003"
                                epoch++
                            }
                        },
                )

                val result = assertIs<AcceptResult.Failure>(service.accept(week(review), review.ctx, RUNNER))

                assertTrue(result.pending)
                assertEquals(1, upstream.writes().size, "A new athlete selection must stop the remaining batch")
                assertEquals(1, journal.pending().size)
            }
        }

    private suspend fun withBatchAccept(
        extraDeviations: List<AcceptedDeviationRecord> = emptyList(),
        block: suspend WriteHarness.(AcceptService, AcceptReview, BrowserWriteJournal, CalendarEditSession, AcceptSession) -> Unit,
    ) {
        withWriteHarness(batchUpstream()) {
            val preferencesToSeed =
                acceptPreferences().let { preferences ->
                    if (extraDeviations.isEmpty()) {
                        preferences
                    } else {
                        val plan = preferences.plans.getValue("$PLAN_FOLDER")
                        preferences.copy(
                            plans =
                                preferences.plans +
                                    (
                                        "$PLAN_FOLDER" to
                                            plan.copy(acceptedDeviations = plan.acceptedDeviations + extraDeviations)
                                    ),
                        )
                    }
                }
            seedPreferences(preferencesToSeed)
            val journal = BrowserWriteJournal(databaseName, COACH)
            val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
            try {
                val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                val reviewSession = calendarEditSession(client, BrowserWriteCoordinator(COACH), preferences)
                val acceptingSession = acceptSession(reviewSession)
                val service = browserAcceptService(acceptingSession, journal)
                block(service, acceptReview(reviewSession), journal, reviewSession, acceptingSession)
            } finally {
                client.close()
            }
        }
    }

    private fun service(
        session: AcceptSession,
        journal: BrowserWriteJournal,
    ): AcceptService = browserAcceptService(session, journal)

    private fun week(review: AcceptReview): Suggestion =
        review.suggestion.copy(
            action = SuggestionAction.TrimWeek,
            weekEdits =
                listOf(
                    WeekEdit(
                        EDITED_WORKOUT,
                        ACCEPT_DATE,
                        WorkoutKind.EASY,
                        WorkoutSnapshot("Easy 8 km", null, "- 8km Z2 Pace"),
                        ACCEPT_AFTER,
                        2.0,
                        6.0,
                        VolumeUnit.DISTANCE_M,
                        true,
                    ),
                    WeekEdit(
                        5_005L,
                        LocalDate(2026, 12, 10),
                        WorkoutKind.LONG,
                        WorkoutSnapshot("Long run 18 km", null, "- 18km Z2 Pace"),
                        ACCEPT_AFTER,
                        12.0,
                        6.0,
                        VolumeUnit.DISTANCE_M,
                        true,
                    ),
                ),
        )

    private fun calendarEdit(): Suggestion =
        Suggestion(
            ruleId = "synthetic",
            reason = "Synthetic suggestion",
            citation = "Synthetic",
            targetWorkoutId = 7001,
            targetDate = LocalDate(2026, 12, 9),
            groupId = null,
            writable = true,
            before = WorkoutSnapshot("Easy 5 km", null, "- 5km Z2 Pace"),
            after = ACCEPT_AFTER,
            currentValue = null,
            proposedValue = null,
            fingerprint = "synthetic-calendar",
            action = SuggestionAction.CalendarEdit,
            calendarWorkout = true,
        )

    private fun calendarWeek(): Suggestion =
        calendarEdit().copy(
            action = SuggestionAction.TrimWeek,
            weekEdits =
                listOf(
                    WeekEdit(
                        7001,
                        LocalDate(2026, 12, 9),
                        WorkoutKind.EASY,
                        checkNotNull(calendarEdit().before),
                        ACCEPT_AFTER,
                        1.0,
                        4.0,
                        VolumeUnit.DISTANCE_M,
                        true,
                    ),
                    WeekEdit(
                        7002,
                        LocalDate(2026, 12, 10),
                        WorkoutKind.EASY,
                        WorkoutSnapshot("Easy 6 km", null, "- 6km Z2 Pace"),
                        ACCEPT_AFTER,
                        2.0,
                        4.0,
                        VolumeUnit.DISTANCE_M,
                        true,
                    ),
                ),
        )

    private fun calendarBatch(date: LocalDate) =
        PendingAcceptBatch(
            id = "",
            athleteId = RUNNER,
            ownerId = COACH,
            planResourceFolderId = PLAN_FOLDER,
            analysedToday = LocalDate(2026, 12, 7),
            eventIds = listOf(7001),
            dates = listOf(date),
        )

    private fun batchUpstream() =
        acceptUpstream { state ->
            state
                .editWorkout(COACH, 5_005L) { it.copy(day = 10) }
                .editEvent(RUNNER, 6_005L) { it.copy(startDateLocal = "2026-12-10T00:00:00") }
                .withEvent(
                    RUNNER,
                    EventDto(
                        id = 7001,
                        category = "WORKOUT",
                        startDateLocal = "2026-12-09T00:00:00",
                        name = "Easy 5 km",
                        description = "- 5km Z2 Pace",
                        type = "Run",
                    ),
                ).withEvent(
                    RUNNER,
                    EventDto(
                        id = 7002,
                        category = "WORKOUT",
                        startDateLocal = "2026-12-10T00:00:00",
                        name = "Easy 6 km",
                        description = "- 6km Z2 Pace",
                        type = "Run",
                    ),
                )
        }
}
