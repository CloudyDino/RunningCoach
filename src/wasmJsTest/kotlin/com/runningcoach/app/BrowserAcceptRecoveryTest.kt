package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserAcceptRecoveryTest {
    @Test
    fun recoveredAcceptReservesItsWorkoutAndDiscoveredEvent() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val journal = BrowserWriteJournal(databaseName, COACH)
                val recovery = BrowserAcceptRecovery(journal)
                val pending = assertNotNull(recovery.begin(RUNNER, COACH, PLAN_FOLDER, 12, "before", "old", "after", "new"))
                assertNull(recovery.begin(RUNNER, COACH, PLAN_FOLDER, 12, "before", "old", "after", "new"))
                val display =
                    BrowserScopedWriteIntent("other", "display", listOf(BrowserPreferenceResources.DISPLAY), "synthetic")
                assertTrue(journal.begin(display))
                val event = WriteReservations.calendarEvent(RUNNER, 99)
                val conflicting = BrowserScopedWriteIntent("event", "event", listOf(event), "synthetic")
                assertTrue(journal.begin(conflicting))
                assertNull(recovery.addEvent(pending, 99, TODAY))
                assertEquals(pending, BrowserAcceptRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER).single())
                assertTrue(journal.finish(conflicting))

                val expanded = assertNotNull(recovery.addEvent(pending, 99, TODAY))
                assertEquals(expanded, BrowserAcceptRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER).single())
                assertFalse(journal.begin(conflicting))
                assertFalse(recovery.finish(pending))
                assertTrue(recovery.finish(expanded))
                assertTrue(journal.finish(display))
                assertTrue(journal.pending().isEmpty())
            }
        }
}
