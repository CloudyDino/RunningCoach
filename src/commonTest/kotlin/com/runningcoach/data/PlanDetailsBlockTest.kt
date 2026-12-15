package com.runningcoach.data

import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanDetailsBlockTest {
    private val baselineV1Payload =
        """{"ownerId":"i1","athleteId":"i2","method":"DANIELS","raceDate":null,"raceDistanceMeters":null,"requestedStartDate":null,"runsPerWeek":null,"peakCeiling":null,"basis":null,"goalTimeSec":null,"goalBeforeLayoff":null,"origin":"GENERATED","planType":"RACE","taperWeeks":null,"downWeekEvery":null,"downWeekIndexes":[],"replacedLongestRuns":{},"replacedVolumes":{},"stretches":[],"limitedWeekdays":{},"runCaps":null,"runDays":null,"longRunDay":null,"levels":null,"revisedFrom":null,"realignedLayoff":null,"postRaceVolume":null,"buildPeakWeek":null,"builtOn":null,"pacesEstimated":false,"distanceUnit":null,"walksCounted":null}"""

    private val record =
        PlanRecord(
            folderId = 0,
            ownerId = "i1",
            athleteId = "i2",
            method = "DANIELS",
            raceDate = "2027-05-01",
            requestedStartDate = "2027-01-01",
            goalTimeSec = 3600,
            downWeekIndexes = listOf(-1),
            replacedVolumes = mapOf(-1 to 25.0),
            walksCounted = false,
            movedEvents = mapOf(9L to MovedEventRecord(10L, "i2")),
            movedWorkouts = mapOf(10L to "2027-01-02"),
            acceptedDeviations = listOf(AcceptedDeviationRecord(10, "2027-01-02", "rule", null, "private reason")),
            deletedWorkouts = mapOf(11L to DeletedWorkoutRecord("2027-01-02", "i2", 12L, DeletionState.COMPLETE)),
            browserHistoryStartedOn = "2027-01-01",
        )

    @Test
    fun `details round trip without local history or folder id`() {
        val description = PlanDetailsBlock.descriptionFor(record, null)
        val found = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 42))
        assertEquals(
            record.copy(
                folderId = 42,
                movedEvents = emptyMap(),
                movedWorkouts = emptyMap(),
                acceptedDeviations = emptyList(),
                deletedWorkouts = emptyMap(),
                browserHistoryStartedOn = null,
            ),
            found.record,
        )
        assertFalse(description.contains("private reason"))
        assertFalse(description.contains("\"movedEvents\""))
        assertFalse(description.contains("\"movedWorkouts\""))
        assertFalse(description.contains("\"acceptedDeviations\""))
        assertFalse(description.contains("\"deletedWorkouts\""))
        assertFalse(description.contains("\"browserHistoryStartedOn\""))
        assertFalse(description.contains("\"folderId\""))
        assertFalse(description.contains("\"fitnessAnchor\""))
        assertFalse(description.contains("\"volumeCeilingMeters\""))
        assertFalse(description.contains("\"volumeCeilingMetersConfigured\""))
        assertEquals(
            found.record.copy(folderId = 43),
            assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 43)).record,
        )
    }

    @Test
    fun `an Upper-band plan's long-run cap is shared, a block without it reads none, and a non-positive one is rejected`() {
        val upper = record.copy(danielsMaxRunMeters = 22048.0)
        val description = PlanDetailsBlock.descriptionFor(upper, null)
        assertTrue(description.contains("\"danielsMaxRunMeters\":22048.0"))
        assertEquals(
            22048.0,
            assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 42)).record.danielsMaxRunMeters,
        )
        val none = PlanDetailsBlock.descriptionFor(record, null)
        assertFalse(none.contains("danielsMaxRunMeters"))
        assertNull(assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(none, "i1", "i2", 42)).record.danielsMaxRunMeters)
        assertFailsWith<IllegalArgumentException> { PlanDetailsBlock.descriptionFor(record.copy(danielsMaxRunMeters = 0.0), null) }
    }

    @Test
    fun `the weeks the spike guard held are shared, a block without them reads none, and an out-of-range one is rejected`() {
        val held = record.copy(guardHeldWeeks = listOf(3, 4))
        val description = PlanDetailsBlock.descriptionFor(held, null)
        assertTrue(description.contains("\"guardHeldWeeks\":[3,4]"))
        assertEquals(
            listOf(3, 4),
            assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 42)).record.guardHeldWeeks,
        )
        val none = PlanDetailsBlock.descriptionFor(record, null)
        assertFalse(none.contains("guardHeldWeeks"))
        assertEquals(emptyList(), assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(none, "i1", "i2", 42)).record.guardHeldWeeks)
        assertFailsWith<IllegalArgumentException> { PlanDetailsBlock.descriptionFor(record.copy(guardHeldWeeks = listOf(-1)), null) }
    }

    @Test
    fun `a block written with established volume and recent injury in its basis still reads, and is rewritten without them`() {
        val basis = ProgressionBasisRecord(16_000.0, recentLongestRun = 6_000.0)
        val current = PlanDetailsBlock.descriptionFor(record.copy(basis = basis), null)
        val written = """"basis":{"currentVolume":16000.0,"""
        assertTrue(written in current, current)
        val legacy = current.replace(written, """$written"establishedVolume":20000.0,"recentInjury":false,""")

        val found = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(legacy, "i1", "i2", 42))
        assertEquals(basis, found.record.basis)
        assertEquals(current, PlanDetailsBlock.descriptionFor(found.record, legacy))
        // Every other field is still held to its canonical form.
        assertEquals(PlanDetailsRead.Invalid, PlanDetailsBlock.read(legacy.replace("16000.0", "16000"), "i1", "i2", 42))
    }

    @Test
    fun `older v1 blocks read with defaults and the expanded v1 schema shares anchor and ceilings`() {
        val shared =
            record.copy(
                fitnessAnchor =
                    FitnessAnchorRecord(
                        "MANUAL",
                        "2027-01-02",
                        5000.0,
                        1200.0,
                        AnchorSelector.anchorVdot(
                            AnchorCandidate(AnchorSource.MANUAL, LocalDate(2027, 1, 2), 5000.0, 1200.0, null),
                        ),
                    ),
                volumeCeilingMeters = 25000.0,
                volumeCeilingMetersConfigured = true,
            )
        val description = PlanDetailsBlock.descriptionFor(shared, null)
        val start = description.indexOf("<!-- runningcoach:v1\n") + "<!-- runningcoach:v1\n".length
        val end = description.indexOf("\n/runningcoach -->", start)
        val current = IntervalsJson.parseToJsonElement(description.substring(start, end)).jsonObject
        val legacyKeys =
            setOf(
                "volumeCeilingMeters",
                "volumeCeilingSeconds",
                "volumeCeilingMetersConfigured",
                "volumeCeilingSecondsConfigured",
                "fitnessAnchor",
            )
        val legacyPayload = IntervalsJson.encodeToString(JsonObject.serializer(), JsonObject(current.filterKeys { it !in legacyKeys }))
        val legacyDescription = description.substring(0, start) + legacyPayload + description.substring(end)
        val legacy = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(legacyDescription, "i1", "i2", 42)).record
        assertNull(legacy.fitnessAnchor)
        assertEquals(false, legacy.volumeCeilingMetersConfigured)

        val found = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 42)).record
        assertEquals(shared.fitnessAnchor, found.fitnessAnchor)
        assertEquals(25000.0, found.volumeCeilingMeters)
        assertTrue(found.volumeCeilingMetersConfigured)
        val storedVdot = shared.fitnessAnchor!!.vdot
        assertEquals(
            PlanDetailsRead.Invalid,
            PlanDetailsBlock.read(description.replace("\"vdot\":$storedVdot", "\"vdot\":${storedVdot + 1}"), "i1", "i2", 42),
        )
        assertEquals(
            PlanDetailsRead.Invalid,
            PlanDetailsBlock.read(description.replace("\"fitnessAnchor\":", "\"futureField\":null,\"fitnessAnchor\":"), "i1", "i2", 42),
        )
    }

    @Test
    fun `main-era fitness anchor block without projected flag remains readable`() {
        val candidate = AnchorCandidate(AnchorSource.MANUAL, LocalDate(2027, 1, 2), 5000.0, 1200.0, null)
        val legacyRecord =
            PlanRecord(
                folderId = 42,
                ownerId = "i1",
                athleteId = "i2",
                method = "DANIELS",
                fitnessAnchor =
                    FitnessAnchorRecord(
                        source = AnchorSource.MANUAL.name,
                        date = "2027-01-02",
                        distanceMeters = 5000.0,
                        timeSeconds = 1200.0,
                        vdot = AnchorSelector.anchorVdot(candidate),
                    ),
            )
        // Exact description emitted by PlanDetailsBlock at cac60073 for this anchor.
        val mainEraDescription =
            """Created by RunningCoach.
<!-- runningcoach:v1
{"ownerId":"i1","athleteId":"i2","method":"DANIELS","raceDate":null,"raceDistanceMeters":null,"requestedStartDate":null,"runsPerWeek":null,"peakCeiling":null,"basis":null,"goalTimeSec":null,"goalBeforeLayoff":null,"origin":"GENERATED","planType":"RACE","taperWeeks":null,"downWeekEvery":null,"downWeekIndexes":[],"replacedLongestRuns":{},"replacedVolumes":{},"stretches":[],"limitedWeekdays":{},"runCaps":null,"runDays":null,"longRunDay":null,"levels":null,"revisedFrom":null,"realignedLayoff":null,"postRaceVolume":null,"buildPeakWeek":null,"builtOn":null,"pacesEstimated":false,"distanceUnit":null,"walksCounted":null,"fitnessAnchor":{"source":"MANUAL","date":"2027-01-02","distanceMeters":5000.0,"timeSeconds":1200.0,"vdot":49.806233428066335,"activityId":null}}
/runningcoach -->"""

        assertEquals(mainEraDescription, PlanDetailsBlock.descriptionFor(legacyRecord, null))
        assertFalse("\"projected\"" in mainEraDescription)
        val found = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(mainEraDescription, "i1", "i2", 42))
        assertEquals(AnchorSource.MANUAL.name, found.record.fitnessAnchor?.source)
        assertEquals(false, found.record.fitnessAnchor?.projected)
    }

    @Test
    fun `projected anchor flag round-trips in shared plan details`() {
        val projected =
            record.copy(
                fitnessAnchor =
                    FitnessAnchorRecord(
                        source = AnchorSource.MANUAL.name,
                        date = "2027-01-02",
                        distanceMeters = 5000.0,
                        timeSeconds = 1200.0,
                        vdot =
                            AnchorSelector.anchorVdot(
                                AnchorCandidate(
                                    AnchorSource.MANUAL,
                                    LocalDate(2027, 1, 2),
                                    5000.0,
                                    1200.0,
                                    null,
                                ),
                            ),
                        projected = true,
                    ),
            )
        val description = PlanDetailsBlock.descriptionFor(projected, null)

        assertTrue(description.contains("\"projected\":true"))
        assertEquals(
            true,
            assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 42)).record.fitnessAnchor?.projected,
        )
    }

    @Test
    fun `preserves user text and rejects invalid existing blocks`() {
        val original = PlanDetailsBlock.descriptionFor(record, "My notes")
        val withTrailingText = "$original\nMore notes"
        val changed = PlanDetailsBlock.descriptionFor(record.copy(folderId = 42, goalTimeSec = 3500), withTrailingText)
        assertTrue(changed.startsWith("My notes\n"))
        assertTrue(changed.endsWith("\nMore notes"))
        assertEquals(3500, assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(changed, "i1", "i2", 42)).record.goalTimeSec)
        assertFailsWith<IllegalArgumentException> { PlanDetailsBlock.descriptionFor(record, original + "\n" + original) }
    }

    @Test
    fun `goal edit retains other shared intent and user text`() {
        val local = record.copy(folderId = 42, goalTimeSec = 3300, peakCeiling = 40.0)
        val shared = record.copy(folderId = 42, goalTimeSec = 3500, peakCeiling = 55.0)
        val description = PlanDetailsBlock.descriptionFor(shared, "User text") + "\nMore text"

        val edited = PlanDetailsBlock.descriptionForGoalEdit(local, description)
        val result = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(edited, "i1", "i2", 42)).record
        assertEquals(3300, result.goalTimeSec)
        assertEquals(55.0, result.peakCeiling)
        assertTrue(edited.startsWith("User text\n"))
        assertTrue(edited.endsWith("\nMore text"))
        assertFalse(edited.contains("private reason"))

        val first = PlanDetailsBlock.descriptionForGoalEdit(local, "Existing notes")
        assertEquals(40.0, assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(first, "i1", "i2", 42)).record.peakCeiling)
        assertFailsWith<IllegalArgumentException> { PlanDetailsBlock.descriptionForGoalEdit(local, "$description\n$description") }
        assertFailsWith<IllegalArgumentException> { PlanDetailsBlock.descriptionForGoalEdit(local.copy(athleteId = "other"), description) }
    }

    @Test
    fun `rejects invalid schema identity and values`() {
        val description = PlanDetailsBlock.descriptionFor(record, null)
        assertEquals(PlanDetailsRead.Missing, PlanDetailsBlock.read("ordinary notes", "i1", "i2", 42))
        val invalid =
            listOf(
                description,
                description,
                description.replace("\"method\":\"DANIELS\"", "\"method\":\"UNKNOWN\""),
                description.replace("\"goalTimeSec\":3600", "\"goalTimeSec\":-1"),
                description.replace("\"raceDate\":\"2027-05-01\"", "\"raceDate\":\"2027-02-30\""),
                description.replace("\"method\":\"DANIELS\"", "\"method\":\"DANIELS\",\"unknown\":true"),
                description.replace("\"method\":\"DANIELS\"", "\"method\":\"DANIELS\",\"method\":\"DANIELS\""),
                description.replace("runningcoach:v1", "runningcoach:v2"),
                description + "\n" + description,
                description.replace("/runningcoach -->", ""),
                description.replace("DANIELS", "X".repeat(262_145)),
            )
        invalid.forEachIndexed { index, text ->
            val owner = if (index == 0) "other" else "i1"
            val athlete = if (index == 1) "other" else "i2"
            assertEquals(PlanDetailsRead.Invalid, PlanDetailsBlock.read(text, owner, athlete, 42), "case $index")
        }
    }

    @Test
    fun `selection prefers local record and marks missing local history`() {
        val shared = record.copy(folderId = 42, goalTimeSec = 3500, movedWorkouts = mapOf(50L to "2027-01-03"))
        val local = record.copy(folderId = 42)
        val description = PlanDetailsBlock.descriptionFor(shared, null)
        val selected = PlanDetailsBlock.select(local, description, "i1", "i2", 42)!!
        assertTrue(selected.localHistoryAvailable)
        assertTrue(selected.shared)
        assertEquals(
            shared.copy(
                movedEvents = local.movedEvents,
                movedWorkouts = local.movedWorkouts,
                acceptedDeviations = local.acceptedDeviations,
                deletedWorkouts = local.deletedWorkouts,
                sharedDetailsPending = emptySet(),
                sharedDetailsBaseline = SharedPlanDetailsBaseline.from(shared),
                sharedDetailsNotice = false,
                browserHistoryStartedOn = local.browserHistoryStartedOn,
            ),
            selected.record,
        )
        val noLocal = PlanDetailsBlock.select(null, description, "i1", "i2", 42)!!
        assertFalse(noLocal.localHistoryAvailable)
        assertEquals(
            shared.copy(
                movedEvents = emptyMap(),
                movedWorkouts = emptyMap(),
                acceptedDeviations = emptyList(),
                deletedWorkouts = emptyMap(),
                sharedDetailsBaseline = SharedPlanDetailsBaseline.from(shared),
                sharedDetailsNotice = false,
                browserHistoryStartedOn = null,
            ),
            noLocal.record,
        )
        assertEquals(local, PlanDetailsBlock.select(local, "invalid", "i1", "i2", 42)!!.record)
        assertEquals(null, PlanDetailsBlock.select(null, description, "other", "i2", 42))
        val mismatchedLocal = local.copy(ownerId = "other")
        assertEquals(mismatchedLocal, PlanDetailsBlock.withSharedDetails(mismatchedLocal, "ordinary notes", "i1", "i2", 42))
    }

    @Test
    fun `unsynced local goal and ceiling temporarily take precedence over a stale shared block`() {
        val shared = record.copy(folderId = 42, goalTimeSec = 3500, volumeCeilingMeters = 25000.0, volumeCeilingMetersConfigured = true)
        val local =
            record.copy(
                folderId = 42,
                goalTimeSec = 3300,
                volumeCeilingMeters = 24000.0,
                volumeCeilingMetersConfigured = true,
                sharedDetailsPending = setOf(PlanDetailsBlock.GOAL, PlanDetailsBlock.VOLUME_CEILING_METERS),
            )
        val merged = PlanDetailsBlock.withSharedDetails(local, PlanDetailsBlock.descriptionFor(shared, null), "i1", "i2", 42)

        assertEquals(3300, merged?.goalTimeSec)
        assertEquals(24000.0, merged?.volumeCeilingMeters)
        assertEquals(local.sharedDetailsPending, merged?.sharedDetailsPending)
    }

    @Test
    fun `accepts legacy default-filled v1 optional fields and writes them compactly`() {
        val baselineDescription = "Created by RunningCoach.\n<!-- runningcoach:v1\n$baselineV1Payload\n/runningcoach -->"
        val baselineKeys = IntervalsJson.parseToJsonElement(baselineV1Payload).jsonObject.keys
        val legacy = assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(baselineDescription, "i1", "i2", 42)).record

        assertNull(legacy.fitnessAnchor)
        assertEquals(false, legacy.volumeCeilingMetersConfigured)
        val newlyWritten =
            PlanDetailsBlock.descriptionFor(PlanRecord(42, "i1", "i2", "DANIELS"), null)
        val start = newlyWritten.indexOf("<!-- runningcoach:v1\n") + "<!-- runningcoach:v1\n".length
        val end = newlyWritten.indexOf("\n/runningcoach -->", start)
        val payload = newlyWritten.substring(start, end)
        val current = IntervalsJson.parseToJsonElement(payload).jsonObject
        assertEquals(baselineV1Payload, payload)
        assertEquals(baselineKeys, current.keys, "v1 writers retain every baseline key, including null-valued keys")
        assertTrue(PlanDetailsBlock.describes(legacy.copy(folderId = 42), baselineDescription))
    }

    @Test
    fun `a baseline v1 reader's complete key set remains present in default blocks`() {
        val baselineKeys = IntervalsJson.parseToJsonElement(baselineV1Payload).jsonObject.keys
        val description = PlanDetailsBlock.descriptionFor(PlanRecord(42, "i1", "i2", "DANIELS"), null)
        val start = description.indexOf("<!-- runningcoach:v1\n") + "<!-- runningcoach:v1\n".length
        val end = description.indexOf("\n/runningcoach -->", start)
        val written = IntervalsJson.parseToJsonElement(description.substring(start, end)).jsonObject

        assertEquals(baselineKeys, written.keys)
        assertIs<PlanDetailsRead.Found>(PlanDetailsBlock.read(description, "i1", "i2", 42))
    }

    @Test
    fun `legacy local differences use shared details without a stale conflict notice`() {
        val shared = record.copy(folderId = 42, goalTimeSec = 3500)
        val local = record.copy(folderId = 42, goalTimeSec = 3300)
        val merged =
            PlanDetailsBlock.withSharedDetails(
                local.copy(sharedDetailsNotice = true),
                PlanDetailsBlock.descriptionFor(shared, null),
                "i1",
                "i2",
                42,
            )

        assertEquals(3500, merged?.goalTimeSec)
        assertFalse(merged?.sharedDetailsNotice == true)
        assertEquals(SharedPlanDetailsBaseline.from(shared), merged?.sharedDetailsBaseline)
    }

    @Test
    fun `remote goal advances its baseline while a local ceiling remains pending`() {
        val previous =
            record.copy(
                folderId = 42,
                goalTimeSec = 3600,
                volumeCeilingMeters = 20000.0,
                volumeCeilingMetersConfigured = true,
            )
        val baseline = SharedPlanDetailsBaseline.from(previous)
        val local =
            previous.copy(
                volumeCeilingMeters = 24000.0,
                sharedDetailsBaseline = baseline,
                sharedDetailsPending = setOf(PlanDetailsBlock.VOLUME_CEILING_METERS),
            )
        val shared = previous.copy(goalTimeSec = 3500)

        val merged =
            PlanDetailsBlock.withSharedDetails(
                local,
                PlanDetailsBlock.descriptionFor(shared, null),
                "i1",
                "i2",
                42,
            )

        assertEquals(3500, merged?.goalTimeSec)
        assertEquals(24000.0, merged?.volumeCeilingMeters)
        assertEquals(setOf(PlanDetailsBlock.VOLUME_CEILING_METERS), merged?.sharedDetailsPending)
        assertEquals(3500, merged?.sharedDetailsBaseline?.goalTimeSec)
        assertEquals(20000.0, merged?.sharedDetailsBaseline?.volumeCeilingMeters)
        assertFalse(merged?.sharedDetailsNotice == true)
    }

    @Test
    fun `last seen shared details merge remote changes while preserving local edits`() {
        val previous = record.copy(folderId = 42, goalTimeSec = 3600, volumeCeilingMeters = 20000.0)
        val baseline = SharedPlanDetailsBaseline.from(previous)
        val remote = previous.copy(goalTimeSec = 3500, volumeCeilingMeters = 25000.0, volumeCeilingMetersConfigured = true)

        val unchangedLocal = previous.copy(sharedDetailsBaseline = baseline)
        val remoteUpdate =
            PlanDetailsBlock.withSharedDetails(
                unchangedLocal,
                PlanDetailsBlock.descriptionFor(remote, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(3500, remoteUpdate?.goalTimeSec)
        assertEquals(25000.0, remoteUpdate?.volumeCeilingMeters)

        val locallyEdited = previous.copy(goalTimeSec = 3300, sharedDetailsBaseline = baseline)
        val localWins =
            PlanDetailsBlock.withSharedDetails(
                locallyEdited,
                PlanDetailsBlock.descriptionFor(remote, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(3300, localWins?.goalTimeSec)
        assertEquals(25000.0, localWins?.volumeCeilingMeters)
        assertEquals(setOf(PlanDetailsBlock.GOAL), localWins?.sharedDetailsPending)
        assertEquals(
            baseline.copy(volumeCeilingMeters = 25000.0, volumeCeilingMetersConfigured = true),
            localWins?.sharedDetailsBaseline,
        )
    }

    @Test
    fun `shared detail merge handles unchanged local and remote edits without losing a concurrent change`() {
        val previous = record.copy(folderId = 42, goalTimeSec = 3600)
        val baseline = SharedPlanDetailsBaseline.from(previous)
        val remote = previous.copy(goalTimeSec = 3500)

        val unchanged =
            PlanDetailsBlock.withSharedDetails(
                previous.copy(sharedDetailsBaseline = baseline),
                PlanDetailsBlock.descriptionFor(previous, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(3600, unchanged?.goalTimeSec)
        assertEquals(emptySet(), unchanged?.sharedDetailsPending)
        assertEquals(baseline, unchanged?.sharedDetailsBaseline)

        val remoteOnly =
            PlanDetailsBlock.withSharedDetails(
                previous.copy(sharedDetailsBaseline = baseline),
                PlanDetailsBlock.descriptionFor(remote, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(3500, remoteOnly?.goalTimeSec)
        assertEquals(emptySet(), remoteOnly?.sharedDetailsPending)
        assertEquals(SharedPlanDetailsBaseline.from(remote), remoteOnly?.sharedDetailsBaseline)

        val local = previous.copy(goalTimeSec = 3300, sharedDetailsBaseline = baseline)
        val localOnly =
            PlanDetailsBlock.withSharedDetails(
                local,
                PlanDetailsBlock.descriptionFor(previous, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(3300, localOnly?.goalTimeSec)
        assertEquals(setOf(PlanDetailsBlock.GOAL), localOnly?.sharedDetailsPending)
        assertEquals(baseline, localOnly?.sharedDetailsBaseline)
        assertFalse(localOnly?.sharedDetailsNotice == true)

        val bothChanged =
            PlanDetailsBlock.withSharedDetails(
                local,
                PlanDetailsBlock.descriptionFor(remote, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(3300, bothChanged?.goalTimeSec)
        assertEquals(setOf(PlanDetailsBlock.GOAL), bothChanged?.sharedDetailsPending)
        assertEquals(baseline, bothChanged?.sharedDetailsBaseline)
        assertTrue(bothChanged?.sharedDetailsNotice == true)

        val afterGeneratorLoad =
            PlanDetailsBlock.withSharedDetails(
                bothChanged,
                PlanDetailsBlock.descriptionFor(remote, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(baseline, afterGeneratorLoad?.sharedDetailsBaseline)
        assertEquals(setOf(PlanDetailsBlock.GOAL), afterGeneratorLoad?.sharedDetailsPending)
        assertTrue(afterGeneratorLoad?.sharedDetailsNotice == true)

        val converged =
            PlanDetailsBlock.withSharedDetails(
                bothChanged.copy(goalTimeSec = remote.goalTimeSec),
                PlanDetailsBlock.descriptionFor(remote, null),
                "i1",
                "i2",
                42,
            )
        assertEquals(emptySet(), converged?.sharedDetailsPending)
        assertEquals(SharedPlanDetailsBaseline.from(remote), converged?.sharedDetailsBaseline)
        assertFalse(converged?.sharedDetailsNotice == true)
    }
}
