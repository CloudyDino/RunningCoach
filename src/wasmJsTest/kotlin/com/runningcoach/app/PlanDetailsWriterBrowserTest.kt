package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.withWriteHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlanDetailsWriterBrowserTest {
    @Test
    fun successfulSetupVerifiesAndReleasesReservation() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val record = preferences.plans.getValue("$PLAN_FOLDER").copy(goalTimeSec = 3300)
                    assertEquals(PlanDetailsWriteResult.Verified, writer.setup(record))
                    assertEquals(1, upstream.writes().size)
                    assertTrue(writer.pending().isEmpty())
                    assertIs<PlanDetailsWriteResult.Refused>(writer.setup(record))
                    assertTrue(writer.pending().isEmpty())
                    assertEquals(1, upstream.writes().size)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun lostAndMismatchedWritesStayReservedUntilExplicitCheck() =
        runHarnessTest {
            val faults = listOf(Faults.serverError(), Faults.landThenDisconnect(), Faults.unreadableBody(), Faults.dropWrite())
            for (fault in faults) {
                withWriteHarness {
                    val preferences = calendarEditPreferences()
                    seedPreferences(preferences)
                    val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                    try {
                        val store = BrowserPreferencesStore(databaseName)
                        val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                        assertFailsWith<IllegalArgumentException> { PlanDetailsWriter(session, null) }
                        val recovery = BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH))
                        val writer = PlanDetailsWriter(session, recovery)
                        val record = preferences.plans.getValue("$PLAN_FOLDER").copy(goalTimeSec = 3300)
                        upstream.script(ANY_WRITE, behavior = fault)

                        assertIs<PlanDetailsWriteResult.Uncertain>(writer.updateGoal(record))
                        assertEquals(1, upstream.writes().size)
                        val saved = BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)).pending().single()
                        assertTrue(saved.sending)
                        assertIs<PlanDetailsWriteResult.Refused>(writer.updateGoal(record.copy(goalTimeSec = 3400)))
                        assertEquals(1, upstream.writes().size)
                        assertIs<PlanDetailsCheckResult.Checked>(writer.confirmChecked(saved))
                        assertTrue(writer.pending().isEmpty())
                        assertEquals(1, upstream.writes().size)
                    } finally {
                        client.close()
                    }
                }
            }
        }
}
