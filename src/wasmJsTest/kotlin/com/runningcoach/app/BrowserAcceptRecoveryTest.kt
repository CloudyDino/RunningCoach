package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.EventUpdateDto
import com.runningcoach.data.WorkoutUpdateDto
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowserAcceptRecoveryTest {
    @Test
    fun recoveredAcceptReservesItsWorkoutWindowAndDiscoveredEvent() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val journal = BrowserWriteJournal(databaseName, COACH)
                val recovery = BrowserAcceptRecovery(journal)
                val pending = assertNotNull(recovery.begin(RUNNER, COACH, PLAN_FOLDER, 12, TODAY))
                assertNull(recovery.begin(RUNNER, COACH, PLAN_FOLDER, 12, TODAY))
                // The analysis calendar window is held: an availability edit inside it waits, one past it does not.
                val inside = WriteReservations.availabilitySpan(RUNNER, TODAY.plus(30, DateTimeUnit.DAY), TODAY.plus(31, DateTimeUnit.DAY))
                assertFalse(journal.begin(BrowserScopedWriteIntent("inside", "away", listOf(inside), "synthetic")))
                val outside =
                    WriteReservations.availabilitySpan(
                        RUNNER,
                        TODAY.plus(400, DateTimeUnit.DAY),
                        TODAY.plus(401, DateTimeUnit.DAY),
                    )
                val unrelated = BrowserScopedWriteIntent("outside", "away", listOf(outside), "synthetic")
                assertTrue(journal.begin(unrelated))
                val display =
                    BrowserScopedWriteIntent("other", "display", listOf(BrowserPreferenceResources.DISPLAY), "synthetic")
                assertTrue(journal.begin(display))
                val conflicting =
                    BrowserScopedWriteIntent("event", "event", listOf(WriteReservations.calendarEvent(RUNNER, 99)), "synthetic")
                assertTrue(journal.begin(conflicting))
                val next = pending.copy(workoutPut = put(), event = event())
                assertNull(recovery.expand(pending, next))
                assertEquals(pending, BrowserAcceptRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER).single())
                assertTrue(journal.finish(conflicting))

                val expanded = assertNotNull(recovery.expand(pending, next))
                assertEquals(expanded, BrowserAcceptRecovery(BrowserWriteJournal(databaseName, COACH)).pending(RUNNER).single())
                assertFalse(journal.begin(conflicting))
                // A recorded write is never dropped or replaced, only a restore added.
                assertFailsWith<AcceptRecoveryException> { recovery.expand(expanded, expanded.copy(event = null)) }
                assertFailsWith<AcceptRecoveryException> { recovery.expand(expanded, expanded.copy(workoutPut = put("Other"))) }
                val restoring = assertNotNull(recovery.expand(expanded, expanded.copy(restoring = true)))
                assertFailsWith<AcceptRecoveryException> { recovery.expand(restoring, restoring.copy(restoring = false)) }
                assertFalse(recovery.finish(pending))
                assertFalse(recovery.finish(expanded))
                assertTrue(recovery.finish(restoring))
                assertTrue(journal.finish(display))
                assertTrue(journal.finish(unrelated))
                assertTrue(journal.pending().isEmpty())
            }
        }

    private fun put(name: String = "after") = PendingWorkoutPut(12, WorkoutUpdateDto(name, "new"), WorkoutUpdateDto("before", "old"))

    private fun event() =
        PendingAcceptEvent(
            99,
            TODAY,
            EventUpdateDto(name = "after", description = "new", planFolderId = PLAN_FOLDER, planWorkoutId = 12),
            EventUpdateDto(name = "before", description = "old", planFolderId = PLAN_FOLDER, planWorkoutId = 12),
        )
}
