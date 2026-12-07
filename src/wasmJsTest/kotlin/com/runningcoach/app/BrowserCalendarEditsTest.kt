package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.EDITED_EVENT
import com.runningcoach.testing.EDITED_WORKOUT
import com.runningcoach.testing.MOVE_DESTINATION
import com.runningcoach.testing.SWAPPED_WORKOUT
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlin.test.Test
import kotlin.test.assertEquals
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
                val preview =
                    assertIs<MovePreviewResult.Ready>(
                        moves.preview(PLAN_FOLDER, EDITED_WORKOUT, MOVE_DESTINATION, RUNNER),
                    ).preview
                val deletes = WorkoutDeleteService(session)
                val check = assertIs<DeletePreviewResult.Ready>(deletes.check(PLAN_FOLDER, EDITED_WORKOUT, RUNNER)).preview
                assertEquals(MoveSaveResult.NotWritable(NOT_CONFIGURED), moves.save(preview, true, "Synthetic reason", RUNNER))
                assertEquals(DeleteResult.NotWritable(NOT_CONFIGURED), deletes.confirm(check, RUNNER))
                assertTrue(upstream.writes().isEmpty())
            }
        }

    @Test
    fun aPartlyWrittenMoveStaysPendingUntilTheUserConfirmsTheyChecked() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val preview =
                    assertIs<MovePreviewResult.Ready>(edits.moves.preview(PLAN_FOLDER, EDITED_WORKOUT, MOVE_DESTINATION, RUNNER)).preview
                // The workout PUT lands; the event PUT is refused and may still arrive.
                upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                val saved = assertIs<MoveSaveResult.Failure>(edits.moves.save(preview, true, "Synthetic reason", RUNNER))
                assertTrue(saved.uncertain)
                upstream.clearScripts()
                val writes = upstream.writes().size

                assertEquals(listOf(PendingEditResult.Unresolved(PENDING_CALENDAR_EDIT)), edits.moves.reconcile(RUNNER))
                val pending = edits.moves.pendingMoves(RUNNER).single()
                assertEquals(listOf(EDITED_WORKOUT), pending.workoutPuts.map { it.workoutId })
                assertIs<MoveSaveResult.NotWritable>(edits.moves.save(preview, true, "Synthetic reason", RUNNER))

                val checked = assertIs<PendingEditResult.Checked>(edits.moves.confirmCheckedMove(pending.id, RUNNER))
                assertTrue("workout $EDITED_WORKOUT as moved" in checked.message && "event $EDITED_EVENT as before" in checked.message)
                assertTrue(edits.moves.pendingMoves(RUNNER).isEmpty())
                assertEquals(writes, upstream.writes().size, "Reconciling sent a write")
                assertTrue(storedRecord().movedWorkouts.isEmpty(), "A partial move was recorded")
            }
        }

    @Test
    fun aRefusedEventRemovalStaysPendingUntilTheUserConfirmsTheyChecked() =
        runHarnessTest {
            withEdits { session, journal ->
                val edits = BrowserCalendarEdits(session, journal)
                val preview = assertIs<DeletePreviewResult.Ready>(edits.deletes.check(PLAN_FOLDER, EDITED_WORKOUT, RUNNER)).preview
                upstream.script(ANY_WRITE, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                assertTrue(assertIs<DeleteResult.Failure>(edits.deletes.confirm(preview, RUNNER)).uncertain)
                upstream.clearScripts()
                val writes = upstream.writes().size

                edits.deletes.reconcile(RUNNER)
                assertEquals(
                    WorkoutDeletePhase.EVENT,
                    edits.deletes
                        .pendingDeletions(RUNNER)
                        .single()
                        .phase,
                )
                assertIs<DeleteResult.NotWritable>(edits.deletes.retry(PLAN_FOLDER, EDITED_WORKOUT, RUNNER))

                assertIs<PendingEditResult.Checked>(edits.deletes.confirmCheckedDeletion(EDITED_WORKOUT, RUNNER))
                assertTrue(edits.deletes.pendingDeletions(RUNNER).isEmpty())
                assertNull(storedRecord().deletedWorkouts[EDITED_WORKOUT], "The refused deletion is still recorded")
                assertNotNull(upstream.state.eventsOf(RUNNER).firstOrNull { it.id == EDITED_EVENT })
                assertEquals(writes, upstream.writes().size, "Reconciling sent a write")
            }
        }

    @Test
    fun reservationsConflictWithOverlappingWritesAndSurviveAReload() =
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

    private suspend fun WriteHarness.storedRecord() = assertNotNull(storedPreferences()).plans.getValue("$PLAN_FOLDER")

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
    }
}
