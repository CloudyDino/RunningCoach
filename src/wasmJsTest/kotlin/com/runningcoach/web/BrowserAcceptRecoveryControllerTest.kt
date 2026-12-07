package com.runningcoach.web

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AthleteReads
import com.runningcoach.app.browserAcceptService
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.acceptPreferences
import com.runningcoach.testing.acceptReview
import com.runningcoach.testing.acceptUpstream
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class BrowserAcceptRecoveryControllerTest {
    @Test
    fun unfinishedAcceptRemainsVisibleUntilExplicitConfirmation() =
        runHarnessTest {
            initializeTimeZones()
            withWriteHarness(acceptUpstream()) {
                seedPreferences(acceptPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val now = { Instant.parse("2026-12-07T18:00:00Z") }
                    val reads = AthleteReads(client, COACH, listOf(COACH, RUNNER), now, { TimeZone.UTC })
                    reads.select(RUNNER)
                    val store = BrowserPreferencesStore(databaseName)
                    val calendar = BrowserCalendarSession(client, reads, store, now)
                    val accepting = browserAcceptService(BrowserAcceptSession(calendar), BrowserWriteJournal(databaseName, COACH))
                    val review = acceptReview(calendar)
                    upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                    val failure = assertIs<AcceptResult.Failure>(accepting.accept(review.suggestion, review.ctx, RUNNER))
                    assertTrue(failure.pending)
                    upstream.clearScripts()
                    val sent = upstream.writes().size
                    val recovery = BrowserAcceptRecoveryController(COACH, store, accepting)
                    recovery.refresh()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    assertEquals(RUNNER, pending.athleteId)
                    assertTrue(pending.workout.isNotBlank())
                    assertTrue(
                        recovery.state.value.message
                            .orEmpty()
                            .contains("may still arrive"),
                    )
                    assertEquals(sent, upstream.writes().size)
                    recovery.confirmChecked(pending.id)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertTrue(
                        recovery.state.value.message
                            .orEmpty()
                            .contains("could still arrive"),
                    )
                    assertEquals(sent, upstream.writes().size)
                } finally {
                    client.close()
                }
            }
        }
}
