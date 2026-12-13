package com.runningcoach.app

import com.runningcoach.data.ApiCredentials
import com.runningcoach.data.BrowserWriteJournal
import com.runningcoach.data.IntervalsClient
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.loadScoped
import com.runningcoach.domain.VerificationScope
import com.runningcoach.testing.PlanReplacePath
import com.runningcoach.testing.WriteHarness
import com.runningcoach.testing.assertNoBlindPostReplay
import com.runningcoach.testing.runHarnessTest
import com.runningcoach.testing.upstream.FakeIntervalsUpstream.Companion.ANY_WRITE
import com.runningcoach.testing.upstream.Faults
import com.runningcoach.testing.upstream.SyntheticIntervals.API_KEY
import com.runningcoach.testing.upstream.SyntheticIntervals.BLOCKING_RUNNER
import com.runningcoach.testing.upstream.SyntheticIntervals.COACH
import com.runningcoach.testing.upstream.SyntheticIntervals.OTHER_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.PLAN_FOLDER
import com.runningcoach.testing.upstream.SyntheticIntervals.RUNNER
import com.runningcoach.testing.withWriteHarness
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The explicit reconciliation of a browser plan write whose request was not found: send again, or abandon. */
class BrowserPlanWriterTest {
    private val path = PlanReplacePath()

    @Test
    fun createdPlanFoldersPostStartingFitnessAndFatigue() =
        runHarnessTest {
            withPlanWriter { writer ->
                val folder = PlanReplacePath.folder().copy(startingCtl = 52, startingAtl = 47)

                assertIs<CreateResult.Success>(writer.write(folder, CreateMode.CREATE_ONLY, RUNNER))

                val body =
                    Json
                        .parseToJsonElement(upstream.writes().single { it.route.endsWith("/folders") }.body)
                        .jsonObject
                assertEquals(
                    52,
                    body
                        .getValue("starting_ctl")
                        .jsonPrimitive
                        .content
                        .toInt(),
                )
                assertEquals(
                    47,
                    body
                        .getValue("starting_atl")
                        .jsonPrimitive
                        .content
                        .toInt(),
                )
            }
        }

    @Test
    fun alteredFolderDetailsKeepTheWritePendingWithoutSendingWorkouts() =
        runHarnessTest {
            withPlanWriter { writer ->
                upstream.script(
                    ANY_WRITE,
                    behavior =
                        Faults.externalEditAfter { state ->
                            val folder =
                                state.folders
                                    .getValue(COACH)
                                    .values
                                    .single { it.name == PlanReplacePath.FOLDER_NAME }
                            state.withFolder(COACH, folder.copy(description = "Changed"))
                        },
                )
                val failure = assertIs<CreateResult.Failure>(write(writer))
                val pending = assertNotNull(failure.pendingWriteId)
                assertTrue("plan details" in failure.message)
                assertEquals(1, upstream.writes().size)
                upstream.clearScripts()
                assertIs<CreateResult.Failure>(writer.resume(pending))
                assertEquals(1, upstream.writes().size)
                assertEquals(1, BrowserWriteJournal(databaseName, COACH).pending().size)
            }
        }

    @Test
    fun anUnresolvedRequestIsSentAgainOnlyOnceTheUserAllowsIt() =
        runHarnessTest {
            withPlanWriter { writer ->
                upstream.script(ANY_WRITE, behavior = Faults.serverError(500))
                val failed = assertIs<CreateResult.Failure>(write(writer))
                val id = assertNotNull(failed.pendingWriteId, failed.message)
                assertTrue(PlanWriter.PENDING_NOTICE in failed.message, failed.message)

                val writes = upstream.writes().size
                val checked = assertIs<CreateResult.Failure>(writer.resume(id))
                assertEquals(id, checked.pendingWriteId)
                assertTrue(PlanWriter.NOT_FOUND in checked.message, checked.message)
                assertEquals(writes, upstream.writes().size, "Checking again sent a request")

                val other = assertIs<CreateResult.Failure>(write(writer, PlanReplacePath.folder().copy(name = "Another plan")))
                assertEquals(PlanWriter.PENDING_WRITE, other.message)
                assertEquals(id, other.pendingWriteId)
                // Another athlete's plan of the same name waits too, and the id it gets resolves the runner's write.
                val sameName =
                    writer.write(PlanReplacePath.folder(), CreateMode.CREATE_ONLY, BLOCKING_RUNNER) as CreateResult.Failure
                assertEquals(id, sameName.pendingWriteId)
                assertEquals(writes, upstream.writes().size, "A second plan was sent while one is pending")

                assertIs<CreateResult.Success>(writer.resume(id, retryUnresolved = true))
                assertNoBlindPostReplay(upstream.exchanges)
                path.verifySucceeded(this, path.review(tab("A")))
            }
        }

    @Test
    fun abandoningReleasesTheWriteAndSaysWhatRemains() =
        runHarnessTest {
            withPlanWriter { writer ->
                // The folder lands, then the first workout is refused.
                upstream.script(ANY_WRITE, skip = 1, behavior = Faults.status(422))
                val failed = assertIs<CreateResult.Failure>(write(writer))
                val id = assertNotNull(failed.pendingWriteId)
                val writes = upstream.writes().size

                val abandoned = assertIs<PlanAbandonResult.Abandoned>(writer.abandon(id))
                val folderId =
                    upstream.state.folders
                        .getValue(COACH)
                        .values
                        .single { it.name == PlanReplacePath.FOLDER_NAME }
                        .id
                assertTrue("Created folder $folderId." in abandoned.message, abandoned.message)
                assertTrue("may still arrive" in abandoned.message, abandoned.message)
                assertEquals(writes, upstream.writes().size, "Abandoning sent a request")
                assertTrue(BrowserWriteJournal(databaseName, COACH).pending().isEmpty())
                // The incomplete folder gets no record, so the app never takes it for a plan it wrote.
                assertNull(storedPreferences()?.plans?.get(folderId.toString()))
                assertEquals(PlanAbandonResult.NotPending, writer.abandon(id))
            }
        }

    @Test
    fun aRetriedApplyThatCanNoLongerBeSentKeepsTheWrite() =
        runHarnessTest {
            withPlanWriter { writer ->
                // The folder and its three workouts land; the apply is refused.
                upstream.script(ANY_WRITE, skip = 4, behavior = Faults.serverError(500))
                val id = assertNotNull(assertIs<CreateResult.Failure>(write(writer)).pendingWriteId)
                val reviewed = path.review(tab("A"))
                upstream.edit { path.makeStale(it, reviewed) }
                val writes = upstream.writes().size

                // The first apply may still arrive, so a retry that can't be sent keeps the write rather than closing it.
                val refused = assertIs<CreateResult.Failure>(writer.resume(id, retryUnresolved = true))
                assertEquals(id, refused.pendingWriteId)
                assertEquals(writes, upstream.writes().size)
                assertEquals(1, BrowserWriteJournal(databaseName, COACH).pending().size)

                val abandoned = assertIs<PlanAbandonResult.Abandoned>(writer.abandon(id))
                assertTrue("Up to 2 old workouts may remain" in abandoned.message, abandoned.message)
                val folderId =
                    upstream.state.folders
                        .getValue(COACH)
                        .values
                        .single { it.name == PlanReplacePath.FOLDER_NAME }
                        .id
                // Complete, the folder keeps its record in case the first apply arrives.
                assertEquals(RUNNER, storedPreferences()?.plans?.get(folderId.toString())?.athleteId)
            }
        }

    @Test
    fun aPendingPlanWriteLeavesOtherAthletesAndPlansAvailable() =
        runHarnessTest {
            withPlanWriter { writer ->
                // The runner's replace stops at its apply, holding the replaced plan and the new folder.
                upstream.script(ANY_WRITE, skip = 4, behavior = Faults.serverError(500))
                assertNotNull(assertIs<CreateResult.Failure>(write(writer)).pendingWriteId)
                upstream.clearScripts()
                val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
                try {
                    val session = PlanReplacePath.planSession(tab("B"), client)
                    val read = { athleteId: String, folderId: Long? ->
                        suspend {
                            session.verificationPreferences.preferencesIo("read") {
                                it.loadScoped(preferenceReadResources(athleteId, COACH, folderId))
                            }
                        }
                    }
                    read(BLOCKING_RUNNER, OTHER_FOLDER)()
                    read(RUNNER, null)()
                    session.analysisCurrentThresholdAnchor(BLOCKING_RUNNER)
                    VerificationRunner(session).run(OTHER_FOLDER, 1, null, null, VerificationScope.AfterCreate, BLOCKING_RUNNER)
                    val original = PlanReplacePath.folder()
                    val other =
                        original.copy(
                            name = "Unrelated plan",
                            record = { id -> original.record(id).copy(athleteId = BLOCKING_RUNNER) },
                        )
                    assertIs<CreateResult.Success>(writer.write(other, CreateMode.CREATE_ONLY, BLOCKING_RUNNER))
                    // The plan it replaces stays reserved.
                    assertFailsWith<PreferencesException> { read(RUNNER, PLAN_FOLDER)() }
                } finally {
                    client.close()
                }
                assertEquals(1, BrowserWriteJournal(databaseName, COACH).pending().size)
            }
        }

    @Test
    fun aWriteThatSentNothingIsClearedRatherThanResumed() =
        runHarnessTest {
            withPlanWriter { writer ->
                val recovery = BrowserPlanWriteRecovery(BrowserWriteJournal(databaseName, COACH))
                val draft =
                    PendingPlanWrite(
                        id = "",
                        athleteId = RUNNER,
                        ownerId = COACH,
                        folderName = PlanReplacePath.FOLDER_NAME,
                        folderStart = PlanReplacePath.folder().folderStart,
                        startDate = PlanReplacePath.folder().startDate,
                        apply = true,
                        method = PlanReplacePath.folder().method.id,
                        workouts = emptyList(),
                        record = PlanReplacePath.folder().record(1),
                    )
                val stale = assertNotNull(recovery.begin(draft))

                val cleared = assertIs<CreateResult.Failure>(writer.resume(stale.id))
                assertEquals(PlanWriter.NOTHING_SENT, cleared.message)
                assertNull(cleared.pendingWriteId)
                assertTrue(upstream.writes().isEmpty())

                assertNotNull(recovery.begin(draft))
                assertIs<CreateResult.Success>(write(writer))
            }
        }

    @Test
    fun aSavedPlanWriteWithTheLegacyDefaultFilledDescriptionStillLoads() =
        runHarnessTest {
            withWriteHarness {
                path.seed(this)
                val folder = PlanReplacePath.folder()
                val record = folder.record(PLAN_FOLDER)
                val description = PlanDetailsBlock.descriptionFor(record, null)
                val start = description.indexOf("<!-- runningcoach:v1\n") + "<!-- runningcoach:v1\n".length
                val end = description.indexOf("\n/runningcoach -->", start)
                val current = Json.parseToJsonElement(description.substring(start, end)).jsonObject
                val legacyKeys =
                    current.keys +
                        setOf(
                            "fitnessAnchor",
                            "volumeCeilingMeters",
                            "volumeCeilingSeconds",
                            "volumeCeilingMetersConfigured",
                            "volumeCeilingSecondsConfigured",
                        )
                val defaultFilledJson =
                    Json {
                        encodeDefaults = true
                        explicitNulls = true
                    }
                val legacy =
                    JsonObject(
                        defaultFilledJson
                            .encodeToJsonElement(PlanRecord.serializer(), record)
                            .jsonObject
                            .filterKeys { it in legacyKeys },
                    )
                val legacyDescription = description.substring(0, start) + legacy + description.substring(end)
                val draft =
                    PendingPlanWrite(
                        id = "",
                        athleteId = RUNNER,
                        ownerId = COACH,
                        folderName = folder.name,
                        folderStart = folder.folderStart,
                        startDate = folder.startDate,
                        apply = false,
                        method = folder.method.id,
                        workouts = folder.workouts.map { PendingPlanWorkout(it.day, it.name, it.description) },
                        record = record,
                        folderId = PLAN_FOLDER,
                        sharedDescription = legacyDescription,
                    )
                val recovery = BrowserPlanWriteRecovery(BrowserWriteJournal(databaseName, COACH))
                assertNotNull(recovery.begin(draft))

                assertEquals(
                    legacyDescription,
                    BrowserPlanWriteRecovery(BrowserWriteJournal(databaseName, COACH)).pending().single().sharedDescription,
                )
            }
        }

    private suspend fun WriteHarness.write(
        writer: PlanWriter,
        folder: FolderToWrite = PlanReplacePath.folder(),
    ): CreateResult = writer.write(folder, CreateMode.CREATE_AND_APPLY, RUNNER, path.review(tab("A")))

    private suspend fun withPlanWriter(block: suspend WriteHarness.(PlanWriter) -> Unit) =
        withWriteHarness {
            path.seed(this)
            val client = IntervalsClient(engineFactory(), ApiCredentials(API_KEY), IntervalsClient.BASE_URL, {}, {})
            try {
                block(path.writer(tab("A"), client))
            } finally {
                client.close()
            }
        }
}
