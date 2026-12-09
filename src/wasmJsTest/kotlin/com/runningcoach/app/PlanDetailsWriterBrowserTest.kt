package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserPreferencesAccess
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.domain.VolumeUnit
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
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlanDetailsWriterBrowserTest {
    @Test
    fun goalEditPreservesFolderAndWritesTheGoalToLocalAndSharedDetails() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val before = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    val original = preferences.plans.getValue("$PLAN_FOLDER")
                    assertEquals(PlanDetailsWriteResult.Verified, writer.editGoal(original, 3300, null))
                    val after = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    assertEquals(before - "description", after - "description")
                    assertEquals(3300, storedPreferences()!!.plans.getValue("$PLAN_FOLDER").goalTimeSec)
                    val shared =
                        assertIs<PlanDetailsRead.Found>(
                            PlanDetailsBlock.read(after.getValue("description").jsonPrimitive.content, COACH, RUNNER, PLAN_FOLDER),
                        )
                    assertEquals(3300, shared.record.goalTimeSec)
                    assertTrue(writer.pending().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun goalEditMergesAPlanBlockChangedOnAnotherDevice() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val local = preferences.plans.getValue("$PLAN_FOLDER")
                    val remote = local.copy(volumeCeilingMeters = 22_000.0, volumeCeilingMetersConfigured = true)
                    val description = PlanDetailsBlock.descriptionFor(remote, "Other device's notes")
                    upstream.edit { state ->
                        val folder = state.folders.getValue(COACH).getValue(PLAN_FOLDER)
                        state.withFolder(COACH, folder.copy(description = description))
                    }
                    val expected =
                        requireNotNull(PlanDetailsBlock.withSharedDetails(local, description, COACH, RUNNER, PLAN_FOLDER))

                    assertEquals(PlanDetailsWriteResult.Verified, writer.editGoal(expected, 3300, null))

                    val after = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    val shared =
                        assertIs<PlanDetailsRead.Found>(
                            PlanDetailsBlock.read(after.getValue("description").jsonPrimitive.content, COACH, RUNNER, PLAN_FOLDER),
                        ).record
                    assertEquals(3300, shared.goalTimeSec)
                    assertEquals(22_000.0, shared.volumeCeilingMeters)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun ceilingEditMergesAPlanBlockChangedOnAnotherDevice() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val local = preferences.plans.getValue("$PLAN_FOLDER")
                    val remote = local.copy(volumeCeilingMeters = 22_000.0, volumeCeilingMetersConfigured = true)
                    val description = PlanDetailsBlock.descriptionFor(remote, "Other device's notes")
                    upstream.edit { state ->
                        val folder = state.folders.getValue(COACH).getValue(PLAN_FOLDER)
                        state.withFolder(COACH, folder.copy(description = description))
                    }
                    val expected =
                        requireNotNull(PlanDetailsBlock.withSharedDetails(local, description, COACH, RUNNER, PLAN_FOLDER))

                    assertEquals(
                        PlanDetailsWriteResult.Verified,
                        writer.editVolumeCeiling(expected, VolumeUnit.DISTANCE_M, 24_000.0),
                    )

                    val after = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    val shared =
                        assertIs<PlanDetailsRead.Found>(
                            PlanDetailsBlock.read(after.getValue("description").jsonPrimitive.content, COACH, RUNNER, PLAN_FOLDER),
                        ).record
                    assertEquals(24_000.0, shared.volumeCeilingMeters)
                    assertTrue(shared.volumeCeilingMetersConfigured)
                    assertTrue(writer.pending().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun aLocalGoalWithoutAnOldPendingFlagWinsOverTheSharedBlock() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                val local =
                    preferences.plans.getValue("$PLAN_FOLDER").copy(
                        goalTimeSec = 3400,
                        sharedDetailsBaseline =
                            SharedPlanDetailsBaseline.from(
                                preferences.plans.getValue("$PLAN_FOLDER").copy(goalTimeSec = 3600),
                            ),
                    )
                seedPreferences(preferences.copy(plans = mapOf("$PLAN_FOLDER" to local)))
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val description = PlanDetailsBlock.descriptionFor(local.copy(goalTimeSec = 3600), null)
                    upstream.edit { state ->
                        val folder = state.folders.getValue(COACH).getValue(PLAN_FOLDER)
                        state.withFolder(COACH, folder.copy(description = description))
                    }
                    val expected =
                        requireNotNull(PlanDetailsBlock.withSharedDetails(local, description, COACH, RUNNER, PLAN_FOLDER))
                    assertEquals(3400, expected.goalTimeSec)
                    assertTrue(PlanDetailsBlock.GOAL in expected.sharedDetailsPending)

                    assertEquals(PlanDetailsWriteResult.Verified, writer.editGoal(expected, 3200, null))
                    assertEquals(3200, storedPreferences()!!.plans.getValue("$PLAN_FOLDER").goalTimeSec)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun volumeCeilingEditPersistsLocallyAndInTheSharedPlanBlock() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val original = preferences.plans.getValue("$PLAN_FOLDER")
                    assertEquals(PlanDetailsWriteResult.Verified, writer.editVolumeCeiling(original, VolumeUnit.DISTANCE_M, 24000.0))
                    val saved = storedPreferences()!!.plans.getValue("$PLAN_FOLDER")
                    assertEquals(24000.0, saved.volumeCeilingMeters)
                    assertTrue(saved.volumeCeilingMetersConfigured)
                    val folder = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    val shared =
                        assertIs<PlanDetailsRead.Found>(
                            PlanDetailsBlock.read(folder.getValue("description").jsonPrimitive.content, COACH, RUNNER, PLAN_FOLDER),
                        ).record
                    assertEquals(24000.0, shared.volumeCeilingMeters)
                    assertTrue(shared.volumeCeilingMetersConfigured)
                    assertTrue(writer.pending().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun volumeCeilingEditWorksWhenThePlanExistsOnlyInTheSharedBlock() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val access = BrowserPreferencesAccess(store, COACH)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), access)
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val local = preferences.plans.getValue("$PLAN_FOLDER")
                    assertEquals(PlanDetailsWriteResult.Verified, writer.setup(local))
                    access.update { it.copy(plans = emptyMap()) }
                    val folder = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    val shared =
                        assertIs<PlanDetailsRead.Found>(
                            PlanDetailsBlock.read(folder.getValue("description").jsonPrimitive.content, COACH, RUNNER, PLAN_FOLDER),
                        ).record

                    assertEquals(PlanDetailsWriteResult.Verified, writer.editVolumeCeiling(shared, VolumeUnit.DISTANCE_M, 24_000.0))

                    val saved = storedPreferences()!!.plans.getValue("$PLAN_FOLDER")
                    assertEquals(24_000.0, saved.volumeCeilingMeters)
                    assertTrue(saved.volumeCeilingMetersConfigured)
                    val updated = client.getFolderDocuments(COACH).single { it["id"]?.jsonPrimitive?.content == "$PLAN_FOLDER" }
                    val updatedShared =
                        assertIs<PlanDetailsRead.Found>(
                            PlanDetailsBlock.read(updated.getValue("description").jsonPrimitive.content, COACH, RUNNER, PLAN_FOLDER),
                        ).record
                    assertEquals(24_000.0, updatedShared.volumeCeilingMeters)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun uncertainVolumeCeilingEditIsJournaledAndNeverResent() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val original = preferences.plans.getValue("$PLAN_FOLDER")
                    upstream.script(ANY_WRITE, behavior = Faults.landThenDisconnect())
                    assertIs<PlanDetailsWriteResult.Uncertain>(
                        writer.editVolumeCeiling(original, VolumeUnit.DISTANCE_M, 24000.0),
                    )
                    val pending = writer.pending().single()
                    assertTrue(pending.sending)
                    assertIs<PlanDetailsWriteResult.Refused>(
                        writer.editVolumeCeiling(
                            original.copy(volumeCeilingMeters = 24000.0, volumeCeilingMetersConfigured = true),
                            VolumeUnit.DISTANCE_M,
                            25000.0,
                        ),
                    )
                    assertEquals(1, upstream.writes().size)
                    assertIs<PlanDetailsCheckResult.Checked>(writer.confirmChecked(pending))
                    assertTrue(writer.pending().isEmpty())
                    assertEquals(24000.0, storedPreferences()!!.plans.getValue("$PLAN_FOLDER").volumeCeilingMeters)
                    assertEquals(1, upstream.writes().size)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun goalEditKeepsLocalValueAndReservesItAfterAnUncertainFolderWrite() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val original = preferences.plans.getValue("$PLAN_FOLDER")
                    upstream.script(ANY_WRITE, behavior = Faults.landThenDisconnect())
                    assertIs<PlanDetailsWriteResult.Uncertain>(writer.editGoal(original, 3300, null))
                    val pending = writer.pending().single()
                    assertTrue(pending.sending)
                    assertIs<PlanDetailsWriteResult.Refused>(writer.editGoal(original.copy(goalTimeSec = 3300), 3400, null))
                    assertEquals(1, upstream.writes().size)
                    assertIs<PlanDetailsCheckResult.Checked>(writer.confirmChecked(pending))
                    assertTrue(writer.pending().isEmpty())
                    assertEquals(3300, storedPreferences()!!.plans.getValue("$PLAN_FOLDER").goalTimeSec)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun changedRecordIsRefusedBeforeTheFolderWrite() =
        runHarnessTest {
            withWriteHarness {
                val preferences = calendarEditPreferences()
                seedPreferences(preferences)
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val store = BrowserPreferencesStore(databaseName)
                    val session = calendarEditSession(client, BrowserWriteCoordinator(COACH), BrowserPreferencesAccess(store, COACH))
                    val writer = PlanDetailsWriter(session, BrowserPlanDetailsRecovery(BrowserWriteJournal(databaseName, COACH)))
                    val stale = preferences.plans.getValue("$PLAN_FOLDER").copy(goalTimeSec = 9999)
                    assertIs<PlanDetailsWriteResult.Refused>(writer.editGoal(stale, 3300, null))
                    assertIs<PlanDetailsWriteResult.Refused>(
                        writer.editGoal(preferences.plans.getValue("$PLAN_FOLDER").copy(athleteId = COACH), 3300, null),
                    )
                    assertIs<PlanDetailsWriteResult.Refused>(
                        writer.editGoal(preferences.plans.getValue("$PLAN_FOLDER"), 86401, null),
                    )
                    assertTrue(upstream.writes().isEmpty())
                    assertTrue(writer.pending().isEmpty())
                } finally {
                    client.close()
                }
            }
        }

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
