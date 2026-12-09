package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferenceResources
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserRecordStore
import com.runningcoach.data.BrowserScopedWriteIntent
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PreferenceResources
import com.runningcoach.testing.calendarEditPreferences
import com.runningcoach.testing.calendarEditSession
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.TODAY
import com.runningcoach.testing.withWriteHarness
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BrowserPlanDetailsRecoveryTest {
    @Test
    fun folderReservationSurvivesReloadAndDoesNotStoreFolderMetadata() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val journal = BrowserWriteJournal(databaseName, COACH)
                val recovery = BrowserPlanDetailsRecovery(journal)
                val pending = assertNotNull(recovery.begin(RUNNER, COACH, PLAN_FOLDER))
                val accepts = BrowserAcceptRecovery(journal)
                val moves = BrowserMoveRecovery(journal)
                assertEquals(null, accepts.begin(RUNNER, COACH, PLAN_FOLDER, 12, TODAY), "A folder write did not block Accept")
                assertEquals(null, moves.begin(RUNNER, COACH, PLAN_FOLDER, 12, TODAY, listOf(12)), "A folder write did not block Move")
                val conflicting =
                    BrowserScopedWriteIntent(
                        "other",
                        "other",
                        listOf(WriteReservations.libraryWorkout(COACH, PLAN_FOLDER, 12)),
                        "unrelated",
                    )
                assertFalse(journal.begin(conflicting))
                val localEdit =
                    BrowserScopedWriteIntent(
                        "local",
                        "local",
                        listOf(BrowserPreferenceResources.plan(PLAN_FOLDER.toString())),
                        "local edit",
                    )
                assertFalse(journal.begin(localEdit))
                val sending = assertNotNull(recovery.markSending(pending))
                assertFailsWith<PlanDetailsRecoveryException> { recovery.markSending(sending) }
                assertEquals(listOf(sending), BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)).pending())
                val details = journal.pending().single().details
                assertEquals(
                    setOf("id", "athleteId", "ownerId", "folderId", "sending"),
                    Json.parseToJsonElement(details).jsonObject.keys,
                )
                assertFalse(recovery.finish(pending))
                assertTrue(recovery.finish(sending))
                assertTrue(journal.begin(localEdit))
                assertTrue(journal.finish(localEdit))
                assertTrue(journal.begin(conflicting))
                assertTrue(journal.finish(conflicting))

                val accept = assertNotNull(accepts.begin(RUNNER, COACH, PLAN_FOLDER, 12, TODAY))
                assertEquals(null, recovery.begin(RUNNER, COACH, PLAN_FOLDER), "Accept did not block a folder write")
                assertTrue(accepts.finish(accept))
                val move = assertNotNull(moves.begin(RUNNER, COACH, PLAN_FOLDER, 12, TODAY, listOf(12)))
                assertEquals(null, recovery.begin(RUNNER, COACH, PLAN_FOLDER), "Move did not block a folder write")
                assertTrue(moves.finish(move))
            }
        }

    @Test
    fun previousReleasePlanDetailsIntentCanBeListedAndCheckedAgain() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val journal = BrowserWriteJournal(databaseName, COACH)
                    val recovery = BrowserPlanDetailsRecovery(journal)
                    val original = preferences.plans.getValue("$PLAN_FOLDER")
                    val writer =
                        PlanDetailsWriter(
                            calendarEditSession(
                                client,
                                BrowserWriteCoordinator(COACH),
                                BrowserPreferencesAccess(BrowserPreferencesStore(databaseName), COACH),
                            ),
                            recovery,
                        )
                    upstream.script(ANY_WRITE, behavior = Faults.landThenDisconnect())
                    assertIs<PlanDetailsWriteResult.Uncertain>(writer.editGoal(original, 3300, null))
                    val pending = writer.pending().single()
                    assertTrue(pending.sending)
                    val current = journal.pending().single { it.id == pending.id }
                    assertTrue(journal.finish(current))
                    val legacy =
                        current.copy(
                            resources =
                                listOf(
                                    WriteReservations.libraryFolder(pending.ownerId, pending.folderId),
                                    PreferenceResources.plan(pending.folderId.toString()),
                                ),
                        )
                    assertTrue(journal.begin(legacy))

                    assertEquals(listOf(pending), recovery.pending())
                    val writes = upstream.writes().size
                    assertIs<PlanDetailsCheckResult.Checked>(writer.confirmChecked(pending))
                    assertTrue(writer.pending().isEmpty())
                    assertEquals(writes, upstream.writes().size, "Checking a legacy plan-details intent resent a PUT")
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun missingHistoryCannotReserveAWrite() =
        runHarnessTest {
            withWriteHarness {
                val recovery = BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH))
                assertFailsWith<PlanDetailsRecoveryException> { recovery.begin(RUNNER, COACH, PLAN_FOLDER) }
            }
        }

    @Test
    fun aCorruptRecordIsNotReadAsNothingPending() =
        runHarnessTest {
            withWriteHarness {
                corruptStoredRecord()
                val recovery = BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH))
                assertFailsWith<PlanDetailsRecoveryException> { recovery.pending() }
            }
        }

    @Test
    fun anotherOwnersRecordIsNotReadAsNothingPending() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = RUNNER))
                val recovery = BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH))
                assertFailsWith<PlanDetailsRecoveryException> { recovery.pending() }
            }
        }

    @Test
    fun aLegacyPendingWriteIsNotReadAsNothingPending() =
        runHarnessTest {
            withWriteHarness {
                seedPreferences(AppPreferences(ownerAthleteId = COACH))
                val records = BrowserRecordStore(databaseName)
                assertTrue(records.beginPending(assertNotNull(records.load()).revision, "legacy"))
                val recovery = BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH))
                assertFailsWith<PlanDetailsRecoveryException> { recovery.pending() }
            }
        }

    @Test
    fun missingHistoryHasNothingPending() =
        runHarnessTest {
            withWriteHarness {
                val journal = BrowserWriteJournal(databaseName, COACH)
                assertEquals(emptyList(), BrowserPlanDetailsRecovery(journal).pending())
                assertFailsWith<com.runningcoach.data.BrowserPendingWriteException> { journal.pending() }
                assertEquals(null, storedPreferences())
            }
        }
}
