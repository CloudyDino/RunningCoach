package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.FolderDto
import com.runningcoach.data.IntervalsClient
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.testing.ACCEPT_AFTER
import com.runningcoach.testing.AcceptReview
import com.runningcoach.testing.EDITED_DEVIATION
import com.runningcoach.testing.EDITED_EVENT
import com.runningcoach.testing.EDITED_WORKOUT
import com.runningcoach.testing.HarnessTab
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BrowserAcceptServiceTest {
    @Test
    fun aPickedNonAppliedPlanAcceptWritesOnlyItsLibraryWorkout() =
        runHarnessTest {
            runPickedPlanAccept { service, review, journal, _ ->
                val result = assertIs<AcceptResult.Success>(service.accept(review.suggestion, review.ctx, RUNNER))
                assertEquals(listOf(PICKED_WORKOUT_ROUTE), upstream.writes().map { it.route })
                assertEquals(1, result.written.size)
                assertTrue(journal.pending().isEmpty())
            }
        }

    @Test
    fun aPickedNonAppliedAcceptWithALostResponseStaysPendingUntilCheckAgain() =
        runHarnessTest {
            runPickedPlanAccept { service, review, journal, _ ->
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        UpstreamBehavior {
                            proceed()
                            upstream.script(
                                "GET",
                                route = "/athlete/$COACH/workouts.*",
                                times = Int.MAX_VALUE,
                                behavior = Faults.serverError(503),
                            )
                            FakeIntervalsUpstream.error(502)
                        },
                )
                val failed = assertIs<AcceptResult.Failure>(service.accept(review.suggestion, review.ctx, RUNNER))
                assertTrue(failed.pending)
                assertEquals(1, journal.pending().size)
                upstream.clearScripts()
                val sent = upstream.writes().size
                assertEquals(listOf(PendingEditResult.Settled), service.reconcile())
                assertTrue(journal.pending().isEmpty())
                assertEquals(sent, upstream.writes().size, "Check again resent the workout PUT")
            }
        }

    @Test
    fun aPickedNonAppliedAcceptRefusesToContinueAfterSelectionChanges() =
        runHarnessTest {
            runPickedPlanAccept { service, review, journal, session ->
                val selected = session.selectedAthleteId as MutableStateFlow<String>
                upstream.script(
                    "GET",
                    route = "/athlete/$COACH/workouts.*",
                    behavior =
                        UpstreamBehavior {
                            selected.value = COACH
                            proceed()
                        },
                )
                assertIs<AcceptResult.Stale>(service.accept(review.suggestion, review.ctx, RUNNER, session.selectionEpoch))
                assertTrue(upstream.writes().isEmpty())
                assertTrue(journal.pending().isEmpty())
            }
        }

    @Test
    fun previousReleaseAcceptIntentsCanBeListedReconciledAndCheckedAgain() =
        runHarnessTest {
            runPickedPlanAccept { service, review, journal, _ ->
                val recovery = BrowserAcceptRecovery(journal)
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        UpstreamBehavior {
                            proceed()
                            upstream.script(
                                "GET",
                                route = "/athlete/$COACH/workouts.*",
                                times = Int.MAX_VALUE,
                                behavior = Faults.serverError(503),
                            )
                            FakeIntervalsUpstream.error(502)
                        },
                )
                val failed = assertIs<AcceptResult.Failure>(service.accept(review.suggestion, review.ctx, RUNNER))
                assertTrue(failed.pending)
                val forReconcile = recovery.pending(RUNNER).single()
                assertTrue(forReconcile.sending)
                val current = journal.pending().single { it.id == forReconcile.id }
                assertTrue(journal.finish(current))
                val oldResources =
                    listOf(
                        WriteReservations.libraryWorkout(forReconcile.ownerId, forReconcile.folderId, forReconcile.workoutId),
                        BrowserPreferenceResources.plan(forReconcile.folderId.toString()),
                        analysisAvailabilityReservation(forReconcile.athleteId, forReconcile.analysedToday),
                    ) +
                        listOfNotNull(
                            forReconcile.event?.let {
                                WriteReservations.linkedCalendarEvent(
                                    forReconcile.athleteId,
                                    it.eventId,
                                    forReconcile.ownerId,
                                    forReconcile.folderId,
                                    forReconcile.workoutId,
                                )
                            },
                        )
                assertTrue(journal.begin(current.copy(resources = oldResources)))
                assertEquals(listOf(forReconcile), recovery.pending(RUNNER))
                upstream.clearScripts()
                val writes = upstream.writes().size
                assertEquals(listOf(PendingEditResult.Settled), service.reconcile())
                // The workout PUT landed, so reconciliation records and releases it without resending.
                assertEquals(writes, upstream.writes().size)

                val forCheckAgain =
                    assertNotNull(
                        recovery.begin(RUNNER, COACH, review.ctx.folderId, PICKED_WORKOUT, review.ctx.analysedToday),
                    )
                val forCheckAgainCurrent = journal.pending().single { it.id == forCheckAgain.id }
                assertTrue(journal.finish(forCheckAgainCurrent))
                val checkAgainLegacyResources =
                    listOf(
                        WriteReservations.libraryWorkout(forCheckAgain.ownerId, forCheckAgain.folderId, forCheckAgain.workoutId),
                        BrowserPreferenceResources.plan(forCheckAgain.folderId.toString()),
                        analysisAvailabilityReservation(forCheckAgain.athleteId, forCheckAgain.analysedToday),
                    ) +
                        listOfNotNull(
                            forCheckAgain.event?.let {
                                WriteReservations.linkedCalendarEvent(
                                    forCheckAgain.athleteId,
                                    it.eventId,
                                    forCheckAgain.ownerId,
                                    forCheckAgain.folderId,
                                    forCheckAgain.workoutId,
                                )
                            },
                        )
                assertTrue(journal.begin(forCheckAgainCurrent.copy(resources = checkAgainLegacyResources)))
                assertEquals(listOf(forCheckAgain), recovery.pending(RUNNER))
                assertEquals(PendingEditResult.Released, service.confirmCheckedAccept(forCheckAgain.id))
                assertTrue(journal.pending().isEmpty())
                assertEquals(writes, upstream.writes().size, "Recovering a legacy intent resent a workout PUT")
            }
        }

    @Test
    fun aServiceWithoutBatchRecoveryRefusesWeekAndCalendarAcceptWithoutWriting() =
        runHarnessTest {
            withAccepts { service, review, _ ->
                val week = review.suggestion.copy(action = SuggestionAction.TrimWeek)
                assertIs<AcceptResult.NotWritable>(service.accept(week, review.ctx, RUNNER))
                assertIs<AcceptResult.NotWritable>(
                    service.acceptCalendar(review.suggestion, CalendarCheck(0, emptyList(), false, AthleteSettings()), RUNNER),
                )
                assertTrue(upstream.writes().isEmpty())
            }
        }

    @Test
    fun anotherTabCannotSettleOrConfirmWhileAWriteIsInFlight() =
        runHarnessTest {
            for (index in 0..1) {
                withWriteHarness(acceptUpstream()) {
                    seedPreferences(acceptPreferences())
                    val (first, client) = accepts(tab("A"))
                    val (second, otherClient) = accepts(tab("B"))
                    try {
                        val review = acceptReview(calendarEditSession(client, BrowserWriteCoordinator(COACH), preferences()))
                        val entered = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        upstream.script(ANY_WRITE, skip = index, behavior = Faults.pause(entered, release))
                        coroutineScope {
                            val running = async { first.accept(review.suggestion, review.ctx, RUNNER) }
                            entered.await()
                            val writes = upstream.writes().size
                            val pending = (second.pendingAccepts() as PendingEdits.Listed).pending.single()
                            assertEquals(PendingEditResult.Busy, second.confirmCheckedAccept(pending.id), "write ${index + 1}")
                            assertEquals(listOf(PendingEditResult.Busy), second.reconcile(), "write ${index + 1}")
                            assertEquals(listOf(pending), (second.pendingAccepts() as PendingEdits.Listed).pending)
                            assertEquals(writes, upstream.writes().size, "Another tab sent a write")
                            release.complete(Unit)
                            assertIs<AcceptResult.Success>(running.await())
                        }
                    } finally {
                        client.close()
                        otherClient.close()
                    }
                }
            }
        }

    @Test
    fun anUnresolvedAcceptStaysPendingUntilTheUserConfirmsTheyChecked() =
        runHarnessTest {
            withAccepts { service, review, _ ->
                // The workout PUT lands; the event PUT is refused and may still arrive.
                upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                val failed = assertIs<AcceptResult.Failure>(service.accept(review.suggestion, review.ctx, RUNNER))
                assertTrue(failed.pending && "may still arrive" in failed.message, failed.message)
                upstream.clearScripts()
                val writes = upstream.writes().size

                val pending = (service.pendingAccepts() as PendingEdits.Listed).pending.single()
                assertEquals(listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)), service.reconcile())
                assertIs<AcceptResult.NotWritable>(service.accept(review.suggestion, review.ctx, RUNNER))

                val checked = assertIs<PendingEditResult.Checked>(service.confirmCheckedAccept(pending.id))
                assertTrue("workout $EDITED_WORKOUT as written" in checked.message && "event $EDITED_EVENT as before" in checked.message)
                assertTrue(CHECKED_CALENDAR_EDIT in checked.message, "The user is not warned the request could still arrive")
                assertTrue((service.pendingAccepts() as PendingEdits.Listed).pending.isEmpty())
                assertEquals(writes, upstream.writes().size, "Reconciling sent a write")
                val record = checkNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")
                assertEquals(listOf(KEPT_DEVIATION), record.acceptedDeviations, "The written workout kept its deviations")
                assertEquals(PendingEditResult.NotPending, service.confirmCheckedAccept(pending.id))
            }
        }

    @Test
    fun anEventThatAlreadyHoldsTheEditIsNotWrittenAgain() =
        runHarnessTest {
            withAccepts { service, review, journal ->
                // The event follows its workout before the Accept reads it again: there is nothing left to send.
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        Faults.externalEditAfter { state ->
                            state.editEvent(RUNNER, EDITED_EVENT) { it.copy(name = ACCEPT_AFTER.name, description = ACCEPT_AFTER.text) }
                        },
                )
                // What the journal holds whenever the athlete's calendar is read, the read-back included.
                val skips = mutableListOf<Boolean?>()
                upstream.script(
                    "GET",
                    route = "/athlete/$RUNNER/events",
                    times = Int.MAX_VALUE,
                    behavior =
                        UpstreamBehavior {
                            skips += BrowserAcceptRecovery(journal).pending(RUNNER).singleOrNull()?.eventSkipped
                            proceed()
                        },
                )
                assertIs<AcceptResult.Success>(service.accept(review.suggestion, review.ctx, RUNNER))
                assertEquals(listOf("/athlete/$COACH/workouts/$EDITED_WORKOUT"), upstream.writes().map { it.route })
                assertTrue(true in skips, "The event's skipped PUT was not recorded before the read-back: $skips")
                assertTrue(journal.pending().isEmpty())
                assertEquals(listOf(KEPT_DEVIATION), checkNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER").acceptedDeviations)
            }
        }

    @Test
    fun confirmingAnAcceptWhoseRestoreMayStillLandKeepsItsDeviations() =
        runHarnessTest {
            withAccepts { service, review, _ ->
                // The event changes once the workout lands, and the workout's restore is refused but may still land.
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        Faults.externalEditAfter { s ->
                            s.editEvent(RUNNER, EDITED_EVENT) { it.copy(name = "Elsewhere") }
                        },
                )
                upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                assertTrue(assertIs<AcceptResult.Failure>(service.accept(review.suggestion, review.ctx, RUNNER)).pending)
                upstream.clearScripts()
                val pending = (service.pendingAccepts() as PendingEdits.Listed).pending.single()
                assertTrue(pending.restoring)
                assertIs<PendingEditResult.Checked>(service.confirmCheckedAccept(pending.id))
                assertEquals(
                    listOf(EDITED_DEVIATION, KEPT_DEVIATION),
                    checkNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER").acceptedDeviations,
                    "An Accept being undone dropped its deviations",
                )
            }
        }

    @Test
    fun theReadyBrowserServiceAcceptsAndReleases() =
        runHarnessTest {
            withAccepts { _, review, journal ->
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                    val session = acceptSession(calendarEditSession(client, BrowserWriteCoordinator(COACH), preferences))
                    assertIs<AcceptResult.Success>(browserAcceptService(session, journal).accept(review.suggestion, review.ctx, RUNNER))
                    assertTrue(journal.pending().isEmpty())
                    assertEquals(emptyList(), browserAcceptService(session, journal).reconcile())
                } finally {
                    client.close()
                }
            }
        }

    /** [tab]'s browser Accept, guarded by its own coordinator and the origin's Web Locks, and the client to close. */
    private fun WriteHarness.accepts(tab: HarnessTab): Pair<AcceptService, IntervalsClient> {
        val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        val session = acceptSession(calendarEditSession(client, BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard), preferences()))
        return browserAcceptService(session, BrowserWriteJournal(databaseName, COACH)) to client
    }

    private fun WriteHarness.preferences() = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)

    private suspend fun withAccepts(block: suspend WriteHarness.(AcceptService, AcceptReview, BrowserWriteJournal) -> Unit) =
        withWriteHarness(acceptUpstream()) {
            seedPreferences(acceptPreferences())
            val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
            try {
                val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), preferences)
                val journal = BrowserWriteJournal(databaseName, COACH)
                val accepting = acceptSession(session)
                block(
                    AcceptService(accepting, VerificationRunner(accepting), BrowserAcceptRecovery(journal)),
                    acceptReview(session),
                    journal,
                )
            } finally {
                client.close()
            }
        }

    private suspend fun runPickedPlanAccept(
        block: suspend WriteHarness.(
            AcceptService,
            AcceptReview,
            BrowserWriteJournal,
            CalendarEditSession,
        ) -> Unit,
    ) {
        withWriteHarness(
            acceptUpstream { state ->
                val applied =
                    state.workoutsOf(COACH, PLAN_FOLDER).single { it.id == EDITED_WORKOUT }
                state
                    .withFolder(COACH, FolderDto(PICKED_FOLDER, "Synthetic picked plan", "PLAN", "2026-11-30T00:00:00", COACH))
                    .withWorkout(COACH, applied.copy(id = PICKED_WORKOUT, folderId = PICKED_FOLDER))
            },
        ) {
            val preferences = acceptPreferences()
            val appliedRecord = preferences.plans.getValue("$PLAN_FOLDER")
            seedPreferences(
                preferences.copy(
                    plans =
                        preferences.plans +
                            ("$PICKED_FOLDER" to appliedRecord.copy(folderId = PICKED_FOLDER, acceptedDeviations = emptyList())),
                ),
            )
            val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
            try {
                val store = BrowserPreferencesStore(databaseName)
                val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                val journal = BrowserWriteJournal(databaseName, COACH)
                val context = checkNotNull(AnalysisService(session).analyse(PICKED_FOLDER, null).accept)
                val workout = session.folderWorkouts(PICKED_FOLDER).single { it.id == PICKED_WORKOUT }
                val suggestion =
                    Suggestion(
                        ruleId = "synthetic",
                        reason = "Synthetic suggestion",
                        citation = "Synthetic",
                        targetWorkoutId = PICKED_WORKOUT,
                        targetDate = kotlinx.datetime.LocalDate.parse("2026-12-08"),
                        groupId = null,
                        writable = true,
                        before = RulesEngine.snapshot(workout),
                        after = WorkoutSnapshot("Easy 3.7 mi", null, "- 6km Z2 Pace"),
                        currentValue = null,
                        proposedValue = null,
                        fingerprint = "picked-plan-edit",
                        action = SuggestionAction.WorkoutEdit,
                    )
                val service = browserAcceptService(acceptSession(session), journal)
                block(service, AcceptReview(suggestion, context), journal, session)
            } finally {
                client.close()
            }
        }
    }
}

private const val PICKED_FOLDER = 9_001L
private const val PICKED_WORKOUT = 9_002L
private const val PICKED_WORKOUT_ROUTE = "/athlete/$COACH/workouts/$PICKED_WORKOUT"
