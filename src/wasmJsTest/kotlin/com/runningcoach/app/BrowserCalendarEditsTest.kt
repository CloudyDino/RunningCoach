package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.PreferencesAccessException
import com.runningcoach.data.updateScoped
import com.runningcoach.testing.EDITED_EVENT
import com.runningcoach.testing.EDITED_WORKOUT
import com.runningcoach.testing.HarnessTab
import com.runningcoach.testing.MOVE_DESTINATION
import com.runningcoach.testing.SWAPPED_WORKOUT
import com.runningcoach.testing.SWAP_DESTINATION
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.assertNoUnsafeResend
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.upstream.UpstreamBehavior
import com.runningcoach.testing.upstream.UpstreamState
import com.runningcoach.testing.withWriteHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserCalendarEditsTest {
    @Test
    fun withoutRecoveryTheBrowserServicesSendNothing() =
        runHarnessTest {
            withEdits { session, _ ->
                val moves = MoveService(session)
                val preview = moves.ready(MOVE_DESTINATION)
                val deletes = WorkoutDeleteService(session)
                val check = deletes.ready()
                assertEquals(MoveSaveResult.NotWritable(NOT_CONFIGURED), moves.save(preview, true, REASON, RUNNER))
                assertEquals(DeleteResult.NotWritable(NOT_CONFIGURED), deletes.confirm(check, RUNNER))
                assertIs<PendingEdits.Failure>(moves.pendingMoves())
                assertIs<PendingEdits.Failure>(deletes.pendingDeletions())
                assertTrue(upstream.writes().isEmpty())
            }
        }

    @Test
    fun aPartlyWrittenMoveStaysPendingUntilTheUserConfirmsTheyChecked() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val preview = edits.moves.ready(MOVE_DESTINATION)
                // The workout PUT lands; the event PUT is refused and may still arrive.
                upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                val saved = assertIs<MoveSaveResult.Failure>(edits.moves.save(preview, true, REASON, RUNNER))
                assertTrue(saved.uncertain)
                upstream.clearScripts()
                val writes = upstream.writes().size

                val pending = edits.moves.listed().single()
                assertEquals(listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)), edits.moves.reconcile())
                assertEquals(listOf(EDITED_WORKOUT), pending.workoutPuts.map { it.workoutId })
                assertIs<MoveSaveResult.NotWritable>(edits.moves.save(preview, true, REASON, RUNNER))

                val checked = assertIs<PendingEditResult.Checked>(edits.moves.confirmCheckedMove(pending.id))
                assertTrue("workout $EDITED_WORKOUT as moved" in checked.message && "event $EDITED_EVENT as before" in checked.message)
                assertTrue(edits.moves.listed().isEmpty())
                assertEquals(writes, upstream.writes().size, "Reconciling sent a write")
                assertTrue(storedRecord().movedWorkouts.isEmpty(), "A partial move was recorded")
            }
        }

    @Test
    fun aLandedMoveWhoseAnswerWasLostIsSettledByTheNextReview() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val preview = edits.moves.ready(MOVE_DESTINATION)
                // Both PUTs land; the event's answer and every read after it fail.
                upstream.script(
                    ANY_WRITE,
                    skip = 1,
                    behavior =
                        UpstreamBehavior {
                            proceed()
                            upstream.script("GET", times = Int.MAX_VALUE, behavior = Faults.serverError(503))
                            FakeIntervalsUpstream.error(502)
                        },
                )
                assertTrue(assertIs<MoveSaveResult.Failure>(edits.moves.save(preview, true, REASON, RUNNER)).uncertain)
                upstream.clearScripts()
                val writes = upstream.writes().size
                val recordAfter =
                    assertNotNull(
                        edits.moves
                            .listed()
                            .single()
                            .recordAfter,
                    )

                assertEquals(listOf(PendingEditResult.Settled), edits.moves.reconcile())
                assertTrue(edits.moves.listed().isEmpty())
                assertEquals(mapOf(EDITED_WORKOUT to "$MOVE_DESTINATION"), storedRecord().movedWorkouts)
                assertEquals(recordAfter, MoveBookkeeping(storedRecord().movedWorkouts, storedRecord().acceptedDeviations))
                assertEquals(writes, upstream.writes().size)
            }
        }

    @Test
    fun previousReleaseMoveIntentsCanBeListedReconciledAndCheckedAgain() =
        runHarnessTest {
            withEdits { session, journal ->
                val recovery = BrowserMoveRecovery(journal)
                val moves = MoveService(session, recovery)
                val preview = moves.ready(MOVE_DESTINATION)
                upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                val result = assertIs<MoveSaveResult.Failure>(moves.save(preview, true, REASON, RUNNER))
                assertTrue(result.uncertain)
                val forReconcile = recovery.pending(RUNNER).single()
                assertTrue(forReconcile.sending)
                val current = journal.pending().single { it.id == forReconcile.id }
                assertTrue(journal.finish(current))
                val oldResources =
                    forReconcile.slots
                        .map { WriteReservations.libraryWorkout(forReconcile.ownerId, forReconcile.folderId, it) } +
                        BrowserPreferenceResources.plan(forReconcile.folderId.toString()) +
                        forReconcile.eventPuts.map {
                            WriteReservations.linkedCalendarEvent(
                                forReconcile.athleteId,
                                it.eventId,
                                forReconcile.ownerId,
                                forReconcile.folderId,
                                it.slotId,
                            )
                        }
                assertTrue(journal.begin(current.copy(resources = oldResources)))
                assertEquals(listOf(forReconcile), recovery.pending(RUNNER))
                val writes = upstream.writes().size
                assertEquals(
                    listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, forReconcile.id)),
                    moves.reconcile(),
                )
                assertIs<PendingEditResult.Checked>(moves.confirmCheckedMove(forReconcile.id))
                assertTrue(journal.pending().isEmpty())
                assertEquals(writes, upstream.writes().size, "Recovering a legacy move resent a PUT")
            }
        }

    @Test
    fun confirmingAPartlyWrittenSwapMapsAnEventThatLostItsPlanLink() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val preview = edits.moves.ready(SWAP_DESTINATION)
                // Both workout PUTs and the first event PUT land, but intervals.icu drops that event's plan link; the second
                // event PUT is refused.
                upstream.script(
                    ANY_WRITE,
                    skip = 2,
                    behavior =
                        Faults.externalEditAfter { s ->
                            s.editEvent(RUNNER, EDITED_EVENT) { it.copy(planFolderId = null, planWorkoutId = null) }
                        },
                )
                upstream.script(ANY_WRITE, skip = 3, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                assertTrue(assertIs<MoveSaveResult.Failure>(edits.moves.save(preview, true, REASON, RUNNER)).uncertain)
                upstream.clearScripts()

                assertIs<PendingEditResult.Checked>(
                    edits.moves.confirmCheckedMove(
                        edits.moves
                            .listed()
                            .single()
                            .id,
                    ),
                )
                assertEquals(mapOf(EDITED_EVENT to MovedEventRecord(EDITED_WORKOUT, RUNNER)), storedRecord().movedEvents)
                assertTrue(storedRecord().movedWorkouts.isEmpty(), "A partial swap was recorded")
            }
        }

    @Test
    fun aRefusedEventRemovalStaysPendingUntilTheUserConfirmsTheyChecked() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val preview = edits.deletes.ready()
                upstream.script(ANY_WRITE, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                assertTrue(assertIs<DeleteResult.Failure>(edits.deletes.confirm(preview, RUNNER)).uncertain)
                upstream.clearScripts()
                val writes = upstream.writes().size

                val pending = edits.deletes.listed().single()
                assertEquals(listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)), edits.deletes.reconcilePending())
                assertEquals(WorkoutDeletePhase.EVENT, pending.phase)
                assertIs<DeleteResult.NotWritable>(edits.deletes.retry(PLAN_FOLDER, EDITED_WORKOUT, RUNNER))

                assertIs<PendingEditResult.Checked>(edits.deletes.confirmCheckedDeletion(pending.id))
                assertTrue(edits.deletes.listed().isEmpty())
                assertNull(storedRecord().deletedWorkouts[EDITED_WORKOUT], "The refused deletion is still recorded")
                assertNotNull(upstream.state.eventsOf(RUNNER).firstOrNull { it.id == EDITED_EVENT })
                assertEquals(writes, upstream.writes().size, "Reconciling sent a write")
            }
        }

    @Test
    fun anotherTabCannotSettleOrConfirmWhileAWriteIsInFlight() =
        runHarnessTest {
            withWriteHarness(SyntheticIntervals.upstream()) {
                seedPreferences(calendarEditPreferences())
                for (deleting in listOf(false, true)) {
                    val (first, client) = edits(tab("A"))
                    val (second, otherClient) = edits(tab("B"))
                    try {
                        val entered = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        upstream.script(ANY_WRITE, behavior = Faults.pause(entered, release))
                        coroutineScope {
                            val running =
                                async {
                                    if (deleting) {
                                        assertIs<DeleteResult.Success>(first.deletes.confirm(first.deletes.ready(), RUNNER))
                                    } else {
                                        assertIs<MoveSaveResult.Success>(
                                            first.moves.save(first.moves.ready(MOVE_DESTINATION), true, REASON, RUNNER),
                                        )
                                    }
                                }
                            entered.await()
                            val writes = upstream.writes().size
                            if (deleting) {
                                val pending = second.deletes.listed().single()
                                assertEquals(PendingEditResult.Busy, second.deletes.confirmCheckedDeletion(pending.id))
                                assertEquals(listOf(PendingEditResult.Busy), second.deletes.reconcilePending())
                                assertFalse(second.deletes.reconcile(RUNNER))
                                assertEquals(listOf(pending), second.deletes.listed())
                            } else {
                                val pending = second.moves.listed().single()
                                assertEquals(PendingEditResult.Busy, second.moves.confirmCheckedMove(pending.id))
                                assertEquals(listOf(PendingEditResult.Busy), second.moves.reconcile())
                                assertEquals(listOf(pending), second.moves.listed())
                            }
                            assertEquals(writes, upstream.writes().size, "Another tab sent a write")
                            release.complete(Unit)
                            running.await()
                        }
                    } finally {
                        client.close()
                        otherClient.close()
                    }
                }
            }
        }

    @Test
    fun reconcileSettlesEveryAthletesPendingEdits() =
        runHarnessTest {
            withEdits { session, journal ->
                // Reserved for another athlete, with nothing sent, while the runner is selected.
                assertNotNull(BrowserMoveRecovery(journal).begin(BLOCKING_RUNNER, COACH, OTHER_FOLDER, 5_101L, TODAY, listOf(5_101L)))
                assertNotNull(BrowserWorkoutDeleteRecovery(journal).begin(BLOCKING_RUNNER, COACH, PLAN_FOLDER, EDITED_WORKOUT, null))
                val edits = BrowserCalendarEdits(session, journal)
                assertEquals(listOf(PendingEditResult.Released), edits.moves.reconcile())
                assertEquals(listOf(PendingEditResult.Released), edits.deletes.reconcilePending())
                assertTrue(journal.pending().isEmpty())
            }
        }

    @Test
    fun anImportedDeletionWhoseReadFailsIsStillReleased() =
        runHarnessTest {
            withEdits { session, journal ->
                val pending = DeletedWorkoutRecord("2026-12-08", RUNNER, EDITED_EVENT, DeletionState.PENDING)
                BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH).update { p ->
                    val record = p.plans.getValue("$PLAN_FOLDER")
                    p.copy(plans = p.plans + ("$PLAN_FOLDER" to record.copy(deletedWorkouts = mapOf(EDITED_WORKOUT to pending))))
                }
                upstream.script("GET", times = Int.MAX_VALUE, behavior = Faults.serverError(503))
                val edits = BrowserCalendarEdits(session, journal)
                assertFalse(edits.deletes.reconcile(RUNNER))
                assertTrue(journal.pending().isEmpty(), "The settling reservation was left behind")
                assertEquals(pending, storedRecord().deletedWorkouts[EDITED_WORKOUT])
            }
        }

    @Test
    fun pendingEditsForAnotherAthleteOrPlanDoNotBlockAPreview() =
        runHarnessTest {
            withEdits { session, journal ->
                val moves = BrowserMoveRecovery(journal)
                val deletes = BrowserWorkoutDeleteRecovery(journal)
                val edits = BrowserCalendarEdits(session, journal)
                val previews =
                    suspend {
                        assertEquals(MoveEntryStatus.Enabled, edits.moves.entryStatus(PLAN_FOLDER, EDITED_WORKOUT, RUNNER))
                        edits.moves.ready(MOVE_DESTINATION)
                        assertEquals(MoveEntryStatus.Enabled, edits.deletes.entryStatus(PLAN_FOLDER, EDITED_WORKOUT, RUNNER))
                        edits.deletes.ready()
                    }
                // Another athlete's pending move.
                val other = assertNotNull(moves.begin(BLOCKING_RUNNER, COACH, OTHER_FOLDER, 5_101L, TODAY, listOf(5_101L)))
                previews()
                assertTrue(moves.finish(other))
                // The same athlete's pending deletion in another plan.
                val elsewhere = assertNotNull(deletes.begin(RUNNER, COACH, OTHER_FOLDER, 5_101L, null))
                previews()
                assertTrue(deletes.finish(elsewhere))
                // A pending move in this plan does hold its preview back.
                val here =
                    assertNotNull(moves.begin(RUNNER, COACH, PLAN_FOLDER, SWAPPED_WORKOUT, SWAP_DESTINATION, listOf(SWAPPED_WORKOUT)))
                assertIs<MovePreviewResult.Failure>(edits.moves.preview(PLAN_FOLDER, EDITED_WORKOUT, MOVE_DESTINATION, RUNNER))
                assertIs<DeletePreviewResult.Failure>(edits.deletes.check(PLAN_FOLDER, EDITED_WORKOUT, RUNNER))
                assertTrue(moves.finish(here))
            }
        }

    @Test
    fun anImportedDeletionIsSettledWhileAnotherAthletesWriteIsPending() =
        runHarnessTest {
            withEdits { session, journal ->
                val pending = DeletedWorkoutRecord("2026-12-08", RUNNER, EDITED_EVENT, DeletionState.PENDING)
                BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH).update { p ->
                    val record = p.plans.getValue("$PLAN_FOLDER")
                    p.copy(plans = p.plans + ("$PLAN_FOLDER" to record.copy(deletedWorkouts = mapOf(EDITED_WORKOUT to pending))))
                }
                val threshold = BrowserThresholdRecovery(journal)
                val held = assertNotNull(threshold.begin(BLOCKING_RUNNER, RUN_SETTINGS + 2, 4.0))
                // Its event is still there, so nothing was removed and the pending deletion is dropped.
                assertTrue(BrowserCalendarEdits(session, journal).deletes.reconcile(RUNNER))
                assertTrue(threshold.finish(held))
                assertNull(storedRecord().deletedWorkouts[EDITED_WORKOUT])
            }
        }

    @Test
    fun aResendAfterTheUserCheckedIsAllowedOnlyByTheirConfirmation() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                // The workout PUT lands, its answer is lost, and the read that would tell fails.
                upstream.script(ANY_WRITE, behavior = landedThenUnreadable())
                assertTrue(
                    assertIs<MoveSaveResult.Failure>(edits.moves.save(edits.moves.ready(MOVE_DESTINATION), true, REASON, RUNNER)).uncertain,
                )
                upstream.clearScripts()
                // The user finds it in intervals.icu and puts it back, then confirms and moves it again.
                upstream.edit { s -> s.editWorkout(COACH, EDITED_WORKOUT) { it.copy(day = 8) } }
                val confirmedAt = upstream.exchanges.size
                assertIs<PendingEditResult.Checked>(
                    edits.moves.confirmCheckedMove(
                        edits.moves
                            .listed()
                            .single()
                            .id,
                    ),
                )
                assertIs<MoveSaveResult.Success>(edits.moves.save(edits.moves.ready(MOVE_DESTINATION), true, REASON, RUNNER))
                assertNoUnsafeResend(upstream.exchanges, setOf(confirmedAt))
                val unconfirmed = assertFailsWith<AssertionError> { assertNoUnsafeResend(upstream.exchanges) }
                assertTrue("was sent again" in unconfirmed.message.orEmpty())
            }
        }

    @Test
    fun aPendingDeletionWhosePlanIsGoneIsReleasedOnlyByTheUser() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                upstream.script(ANY_WRITE, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                assertTrue(assertIs<DeleteResult.Failure>(edits.deletes.confirm(edits.deletes.ready(), RUNNER)).uncertain)
                upstream.clearScripts()
                upstream.edit { it.withoutFolder(PLAN_FOLDER) }
                val pending = edits.deletes.listed().single()
                assertEquals(listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT, pending.id)), edits.deletes.reconcilePending())
                assertIs<PendingEditResult.Checked>(edits.deletes.confirmCheckedDeletion(pending.id))
                assertTrue(journal.pending().isEmpty())
                // Its event is still there, so nothing was removed.
                assertNull(storedRecord().deletedWorkouts[EDITED_WORKOUT])
            }
        }

    @Test
    fun aPendingDeletionWhosePlanIsGoneSettlesOnceEverythingIsGone() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                upstream.script(ANY_WRITE, behavior = landedThenUnreadable())
                assertTrue(assertIs<DeleteResult.Failure>(edits.deletes.confirm(edits.deletes.ready(), RUNNER)).uncertain)
                upstream.clearScripts()
                upstream.edit { it.withoutFolder(PLAN_FOLDER).withoutWorkout(COACH, EDITED_WORKOUT) }
                val writes = upstream.writes().size
                assertEquals(listOf(PendingEditResult.Settled), edits.deletes.reconcilePending())
                assertTrue(journal.pending().isEmpty())
                assertEquals(DeletionState.COMPLETE, storedRecord().deletedWorkouts.getValue(EDITED_WORKOUT).state)
                assertEquals(writes, upstream.writes().size)
            }
        }

    @Test
    fun unrelatedPreferenceSavesDoNotMakeAFinishedEditUncertain() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val other = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
                var saves = 0
                coroutineScope {
                    val saving =
                        launch {
                            while (true) {
                                try {
                                    other.updateScoped(setOf(PreferenceResources.athlete(BLOCKING_RUNNER))) { p ->
                                        p.copy(athleteNames = p.athleteNames + (BLOCKING_RUNNER to "Synthetic ${++saves}"))
                                    }
                                } catch (e: PreferencesAccessException) {
                                    // An independent save that lost to the edit's own; the next one tries again.
                                }
                                delay(1)
                            }
                        }
                    assertIs<MoveSaveResult.Success>(edits.moves.save(edits.moves.ready(MOVE_DESTINATION), true, REASON, RUNNER))
                    assertIs<DeleteResult.Success>(edits.deletes.confirm(edits.deletes.ready(), RUNNER))
                    saving.cancel()
                }
                assertTrue(saves > 0)
                assertTrue(journal.pending().isEmpty())
            }
        }

    /** The write lands, every read after it fails, and its own answer is lost. */
    private fun landedThenUnreadable() =
        UpstreamBehavior {
            proceed()
            upstream.script("GET", times = Int.MAX_VALUE, behavior = Faults.serverError(503))
            FakeIntervalsUpstream.error(502)
        }

    private fun UpstreamState.withoutFolder(folderId: Long) = copy(folders = folders + (COACH to folders.getValue(COACH) - folderId))

    @Test
    fun recordingFailuresBeforeTheFirstRequestReleaseTheReservation() =
        runHarnessTest {
            withEdits { session, journal ->
                val moves = BrowserMoveRecovery(journal)
                val committedThenFailed =
                    object : MoveRecovery by moves {
                        override suspend fun expand(
                            pending: PendingMove,
                            next: PendingMove,
                        ): PendingMove? {
                            moves.expand(pending, next)
                            throw CalendarEditRecoveryException("Synthetic storage failure")
                        }
                    }
                val move = MoveService(session, committedThenFailed)
                assertIs<MoveSaveResult.NotWritable>(move.save(move.ready(MOVE_DESTINATION), true, REASON, RUNNER))
                val deletes = BrowserWorkoutDeleteRecovery(journal)
                val advancedThenFailed =
                    object : WorkoutDeleteRecovery by deletes {
                        override suspend fun advance(
                            pending: PendingWorkoutDelete,
                            phase: String,
                            deletion: DeletedWorkoutRecord?,
                        ): PendingWorkoutDelete? {
                            deletes.advance(pending, phase, deletion)
                            throw CalendarEditRecoveryException("Synthetic storage failure")
                        }
                    }
                val delete = WorkoutDeleteService(session, advancedThenFailed)
                val result = assertIs<DeleteResult.Failure>(delete.confirm(delete.ready(), RUNNER))
                assertFalse(result.uncertain)
                assertTrue(journal.pending().isEmpty(), "A reservation that sent nothing was left behind")
                assertTrue(upstream.writes().isEmpty())
            }
        }

    @Test
    fun reservationsConflictOnlyWithOverlappingWritesAndSurviveAReload() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val moves = BrowserMoveRecovery(BrowserWriteJournal(databaseName, COACH))
                val move =
                    assertNotNull(
                        moves.begin(RUNNER, COACH, PLAN_FOLDER, EDITED_WORKOUT, MOVE_DESTINATION, listOf(EDITED_WORKOUT, SWAPPED_WORKOUT)),
                    )
                val deletes = BrowserWorkoutDeleteRecovery(BrowserWriteJournal(databaseName, COACH))
                assertNull(deletes.begin(RUNNER, COACH, PLAN_FOLDER, SWAPPED_WORKOUT, null), "A deletion overlapped a move")
                assertNull(
                    BrowserSpanChangeRecovery(BrowserWriteJournal(databaseName, COACH)).find(RUNNER, EDITED_EVENT),
                    "An unrelated availability event was reserved",
                )
                // A move holds only its plan's preferences, so the athlete's threshold and other plans stay writable.
                val threshold = BrowserThresholdRecovery(BrowserWriteJournal(databaseName, COACH))
                assertTrue(
                    threshold.finish(assertNotNull(threshold.begin(RUNNER, RUN_SETTINGS + 1, 4.0), "A move blocked a threshold change")),
                )
                val other =
                    assertNotNull(moves.begin(RUNNER, COACH, OTHER_FOLDER, 5_101L, TODAY, listOf(5_101L)), "A move blocked another plan")
                assertTrue(moves.finish(other))
                assertEquals(listOf(move), BrowserMoveRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER))
                assertTrue(moves.finish(move))
                val deletion = assertNotNull(deletes.begin(RUNNER, COACH, PLAN_FOLDER, EDITED_WORKOUT, EDITED_EVENT))
                // The deletion holds the workout and its linked event, so a move of that slot is refused.
                assertNull(moves.begin(RUNNER, COACH, PLAN_FOLDER, EDITED_WORKOUT, MOVE_DESTINATION, listOf(EDITED_WORKOUT)))
                val advanced = assertNotNull(deletes.advance(deletion, WorkoutDeletePhase.EVENT, null))
                assertEquals(listOf(advanced), BrowserWorkoutDeleteRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER))
                assertTrue(deletes.finish(advanced))
            }
        }

    private suspend fun MoveService.ready(destination: kotlinx.datetime.LocalDate) =
        assertIs<MovePreviewResult.Ready>(preview(PLAN_FOLDER, EDITED_WORKOUT, destination, RUNNER)).preview

    private suspend fun WorkoutDeleteService.ready() =
        assertIs<DeletePreviewResult.Ready>(check(PLAN_FOLDER, EDITED_WORKOUT, RUNNER)).preview

    private suspend fun MoveService.listed() = assertIs<PendingEdits.Listed<PendingMove>>(pendingMoves()).pending

    private suspend fun WorkoutDeleteService.listed() = assertIs<PendingEdits.Listed<PendingWorkoutDelete>>(pendingDeletions()).pending

    private suspend fun WriteHarness.storedRecord() = assertNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")

    /** [tab]'s browser services, guarded by its own coordinator and the origin's Web Locks, and the client to close. */
    private fun WriteHarness.edits(tab: HarnessTab): Pair<BrowserCalendarEdits, IntervalsClient> {
        val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        val session =
            calendarEditSession(
                client,
                BrowserWriteCoordinator(COACH, tab.coordinator, tab.guard),
                BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH),
            )
        return BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH)) to client
    }

    private suspend fun withEdits(block: suspend WriteHarness.(CalendarEditSession, BrowserWriteJournal) -> Unit) =
        withWriteHarness(SyntheticIntervals.upstream()) {
            seedPreferences(calendarEditPreferences())
            val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
            try {
                val session =
                    calendarEditSession(
                        client,
                        BrowserWriteCoordinator(COACH),
                        BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH),
                    )
                block(session, BrowserWriteJournal(databaseName, COACH))
            } finally {
                client.close()
            }
        }

    private companion object {
        const val NOT_CONFIGURED = "Browser write recovery is not configured; no change was sent."
        const val REASON = "Synthetic reason"
    }
}
