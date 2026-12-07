package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.testing.ACCEPT_AFTER
import com.runningcoach.testing.AcceptReview
import com.runningcoach.testing.EDITED_EVENT
import com.runningcoach.testing.EDITED_WORKOUT
import com.runningcoach.testing.KEPT_DEVIATION
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.acceptPreferences
import com.runningcoach.testing.acceptReview
import com.runningcoach.testing.acceptSession
import com.runningcoach.testing.acceptUpstream
import com.runningcoach.testing.assertNoUnsafeAcceptResend
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.UpstreamState
import com.runningcoach.testing.withWriteHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BrowserAcceptServiceTest {
    @Test
    fun anEventWithoutItsPlanLinkIsFoundByTheRecordAndReservedByItsWorkout() =
        runHarnessTest {
            val unlinked = { state: UpstreamState ->
                state.editEvent(RUNNER, EDITED_EVENT) { it.copy(planFolderId = null, planWorkoutId = null) }
            }
            val mapped = { record: PlanRecord ->
                record.copy(movedEvents = mapOf(EDITED_EVENT to MovedEventRecord(EDITED_WORKOUT, RUNNER)))
            }
            withAccepts(unlinked, mapped) { service, review, journal ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                upstream.script(ANY_WRITE, skip = 1, behavior = Faults.pause(entered, release))
                coroutineScope {
                    val running = async { service.accept(review.suggestion, review.ctx, RUNNER) }
                    entered.await()
                    val reserved = journal.pending().single().resources
                    val link = WriteReservations.linkedCalendarEvent(RUNNER, EDITED_EVENT, COACH, PLAN_FOLDER, EDITED_WORKOUT)
                    assertTrue(link in reserved, "The mapped event is not reserved by its workout: $reserved")
                    assertTrue(reserved.any { WriteReservations.conflicts(it, WriteReservations.calendarEvent(RUNNER, EDITED_EVENT)) })
                    release.complete(Unit)
                    assertIs<AcceptResult.Success>(running.await())
                }
                val event = upstream.state.event(RUNNER, EDITED_EVENT)
                assertEquals(ACCEPT_AFTER.name to ACCEPT_AFTER.text, event.name to event.description)
                assertEquals(null to null, event.planFolderId to event.planWorkoutId, "The event gained a plan link")
                assertTrue(journal.pending().isEmpty())
                assertNoUnsafeAcceptResend(upstream.exchanges)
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

    private suspend fun withAccepts(
        edit: (UpstreamState) -> UpstreamState = { it },
        record: (PlanRecord) -> PlanRecord = { it },
        block: suspend WriteHarness.(AcceptService, AcceptReview, BrowserWriteJournal) -> Unit,
    ) = withWriteHarness(acceptUpstream(edit)) {
        val prefs = acceptPreferences()
        seedPreferences(prefs.copy(plans = prefs.plans.mapValues { record(it.value) }))
        val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
        try {
            val preferences = BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH)
            val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), preferences)
            val journal = BrowserWriteJournal(databaseName, COACH)
            val accepting = acceptSession(session)
            block(AcceptService(accepting, VerificationRunner(accepting), BrowserAcceptRecovery(journal)), acceptReview(session), journal)
        } finally {
            client.close()
        }
    }
}
