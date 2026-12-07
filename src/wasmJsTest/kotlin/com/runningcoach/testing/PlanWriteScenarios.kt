package com.runningcoach.testing

import com.runningcoach.app.PendingPlanWrite
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUN_SETTINGS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Scenarios a multi-request plan write needs beyond [WritePathMatrix]. Its `cancelledWriteReleasesItsGuards` expects a
 * create to be finished without any further write, but a plan write sends its remaining steps once the cut-short one
 * is found, so [everyInFlightRequestBlocksAFreshAttemptUntilItLands] checks the same rules for each request in turn.
 */
internal class PlanWriteScenarios<R>(
    private val path: WritePathUnderTest<R>,
    private val writes: Int,
    private val token: (R) -> ReplaceToken,
) {
    /**
     * The tab dies while each request in turn is still unanswered. The guards release and an unrelated write proceeds,
     * but a fresh attempt sends nothing while that request may still arrive; once it lands, a fresh attempt finds it and
     * finishes the plan without sending it again.
     */
    suspend fun everyInFlightRequestBlocksAFreshAttemptUntilItLands() {
        for (index in 0 until writes) {
            scenario {
                val first = tab("A")
                val reviewed = path.review(first)
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, skip = index, behavior = Faults.pause(entered, release))
                var abandoned = -1
                try {
                    coroutineScope {
                        val crashed = launch { path.write(first, reviewed) }
                        entered.await()
                        abandoned = upstream.exchanges.last { it.request.isWrite }.sequence
                        path.verifyUncertainRecorded(this@scenario, reviewed)
                        crashed.cancelAndJoin()
                    }
                    val second = tab("B")
                    val unrelated =
                        retryWhileBusy {
                            second.guarded(SyntheticIntervals.BLOCKING_RUNNER, WriteOutcome.BUSY) {
                                val response =
                                    fetchUpstream(
                                        "POST",
                                        "/athlete/${SyntheticIntervals.BLOCKING_RUNNER}/events",
                                        SyntheticIntervals.apiKeyCredential,
                                        """{"category":"NOTE","start_date_local":"2027-01-11T00:00:00","name":"Unrelated"}""",
                                    )
                                if (response.isSuccess) WriteOutcome.SUCCEEDED else WriteOutcome.FAILED
                            }
                        }
                    assertEquals(WriteOutcome.SUCCEEDED, unrelated, "write ${index + 1}: an unrelated write could not proceed")
                    val before = upstream.writes().size
                    val early = retryWhileBusy { path.write(second, path.review(second)) }
                    assertTrue(
                        early in setOf(WriteOutcome.UNCERTAIN, WriteOutcome.BLOCKED),
                        "write ${index + 1}: in flight, returned $early",
                    )
                    assertEquals(before, upstream.writes().size, "write ${index + 1}: sent again while the first was in flight")
                    path.verifyUncertainRecorded(this, reviewed)
                    release.complete(Unit)
                    assertTrue(
                        eventually { upstream.exchanges[abandoned].landed },
                        "write ${index + 1}: the abandoned request did not land",
                    )
                    val finished = retryWhileBusy { path.write(second, path.review(second)) }
                    assertEquals(WriteOutcome.SUCCEEDED, finished, "write ${index + 1}: the landed request was not reconciled")
                    assertNoBlindPostReplay(upstream.exchanges, setOf(abandoned))
                    assertEquals(writes + 1, upstream.writes().size, "write ${index + 1}: a request was sent twice")
                    path.verifySucceeded(this, reviewed)
                } finally {
                    release.complete(Unit)
                }
            }
        }
    }

    /**
     * While the write is between requests, the journal refuses any operation on the replaced plan, the events its
     * prompt counted, or the new folder and its preference record, but allows an unrelated one.
     */
    suspend fun reservesEverythingItMayTouch() =
        scenario {
            val tab = tab("A")
            val reviewed = path.review(tab)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            // The apply, the third write from the end: the folder and its workouts exist by then.
            upstream.script(ANY_WRITE, skip = writes - 3, behavior = Faults.pause(entered, release))
            coroutineScope {
                val running = async { path.write(tab, reviewed) }
                try {
                    entered.await()
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    // Read as stored, whatever the recovery under test reserved for it.
                    val pending = Json.decodeFromString(PendingPlanWrite.serializer(), journal.pending().single().details)
                    val created = checkNotNull(pending.folderId)
                    val announced = token(reviewed).eventIds.sorted()
                    val conflicting =
                        listOf(
                            WriteReservations.linkedCalendarEvent(RUNNER, announced[0], COACH, PLAN_FOLDER, OLD_WORKOUT_OF_FIRST),
                            WriteReservations.calendarEvent(RUNNER, announced[1]),
                            WriteReservations.libraryWorkout(COACH, PLAN_FOLDER, OLD_WORKOUT_OF_FIRST - 3),
                            WriteReservations.libraryWorkout(COACH, created, pending.workoutIds.first()),
                            BrowserPreferenceResources.plan(created.toString()),
                        )
                    conflicting.forEachIndexed { i, resource ->
                        assertFalse(journal.begin(intent("conflict-$i", resource)), "$resource was not reserved")
                    }
                    val unrelated = intent("unrelated", WriteReservations.threshold(RUNNER, RUN_SETTINGS + 1))
                    assertTrue(journal.begin(unrelated), "An unrelated operation was refused")
                    assertTrue(journal.finish(unrelated))
                } finally {
                    release.complete(Unit)
                }
                assertEquals(WriteOutcome.SUCCEEDED, running.await())
            }
            path.verifySucceeded(this, reviewed)
        }

    private fun intent(
        id: String,
        resource: String,
    ) = BrowserScopedWriteIntent(id, "synthetic", listOf(resource), "synthetic")

    private suspend fun scenario(block: suspend WriteHarness.() -> Unit) =
        withWriteHarness(path.upstream()) {
            path.seed(this)
            block()
        }

    private suspend fun retryWhileBusy(attempt: suspend () -> WriteOutcome): WriteOutcome {
        var outcome = WriteOutcome.BUSY
        eventually {
            outcome = attempt()
            outcome != WriteOutcome.BUSY
        }
        return outcome
    }

    companion object {
        /** The old plan's workout linked to the first replaced event (events 6004 and 6005 hold workouts 5004 and 5005). */
        private const val OLD_WORKOUT_OF_FIRST = 5_004L

        fun replace(path: PlanReplacePath = PlanReplacePath()) = PlanWriteScenarios(path, PlanReplacePath.WRITES) { it }

        fun awayRevision() = PlanWriteScenarios(AwayRevisionPath(), AwayRevisionPath.WRITES) { it.token }
    }
}
