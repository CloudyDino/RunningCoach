package com.runningcoach.web

import com.runningcoach.app.BrowserCalendarEdits
import com.runningcoach.app.BrowserWriteCoordinator
import com.runningcoach.app.DeletePreviewResult
import com.runningcoach.app.DeleteResult
import com.runningcoach.app.MovePreviewResult
import com.runningcoach.app.MoveSaveResult
import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.testing.EDITED_WORKOUT
import com.runningcoach.testing.MOVE_DESTINATION
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BrowserCalendarRecoveryTest {
    @Test
    fun pendingDeletionNamesAthleteWorkoutAndDate() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val recovery = BrowserCalendarRecovery(COACH, store, edits, session)
                    val preview = assertIs<DeletePreviewResult.Ready>(edits.deletes.check(PLAN_FOLDER, EDITED_WORKOUT, RUNNER)).preview
                    upstream.script(ANY_WRITE, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                    assertTrue(assertIs<DeleteResult.Failure>(edits.deletes.confirm(preview, RUNNER)).uncertain)
                    upstream.clearScripts()
                    val writes = upstream.writes().size

                    recovery.refresh()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    assertTrue(pending.deletion)
                    assertEquals(RUNNER, pending.athleteId)
                    assertTrue(pending.label.contains("2026-12-08"), pending.label)
                    assertTrue(!pending.label.startsWith("Workout $EDITED_WORKOUT"), pending.label)
                    assertEquals(writes, upstream.writes().size)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun partialMoveRemainsVisibleUntilExplicitRelease() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(calendarEditPreferences())
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val edits = BrowserCalendarEdits(session, BrowserWriteJournal(databaseName, COACH))
                    val recovery = BrowserCalendarRecovery(COACH, store, edits, session)
                    val preview =
                        assertIs<MovePreviewResult.Ready>(edits.moves.preview(PLAN_FOLDER, EDITED_WORKOUT, MOVE_DESTINATION, RUNNER))
                    upstream.script(ANY_WRITE, skip = 1, times = Int.MAX_VALUE, behavior = Faults.serverError(500))
                    assertTrue(assertIs<MoveSaveResult.Failure>(edits.moves.save(preview.preview, true, "reason", RUNNER)).uncertain)
                    upstream.clearScripts()
                    val writes = upstream.writes().size
                    recovery.refresh()
                    val pending =
                        recovery.state.value.pending
                            .single()
                    assertTrue(!pending.deletion)
                    assertEquals(RUNNER, pending.athleteId)
                    assertTrue(pending.label.contains("2026-12-08"), pending.label)
                    assertTrue(pending.label.contains("$MOVE_DESTINATION"), pending.label)
                    assertTrue(!pending.label.startsWith("Workout $EDITED_WORKOUT"), pending.label)
                    assertTrue(
                        recovery.state.value.message
                            .orEmpty()
                            .contains("may still arrive"),
                    )
                    recovery.confirmChecked(pending)
                    assertTrue(
                        recovery.state.value.pending
                            .isEmpty(),
                    )
                    assertTrue(
                        recovery.state.value.message
                            .orEmpty()
                            .contains("could still arrive"),
                    )
                    assertEquals(writes, upstream.writes().size)
                } finally {
                    client.close()
                }
            }
        }
}
