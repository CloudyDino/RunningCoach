package com.runningcoach.data

import com.runningcoach.testing.FakeIntervalsServer
import com.runningcoach.testing.TEST_API_KEY
import com.runningcoach.testing.testClient
import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PreferencesTest {
    @TempDir
    lateinit var dir: Path

    private val file by lazy { dir.resolve("app-data/preferences.json") }

    private val populated =
        AppPreferences(
            ownerAthleteId = "i900001",
            coachedAthleteIds = listOf("i900002", "i900003"),
            athletes =
                mapOf(
                    "i900002" to
                        AthleteSettings(
                            volumeCeilingMeters = 80_000.0,
                            volumeCeilingSeconds = 21_600.0,
                            hardEffortActivityIds = setOf("a17"),
                            manualRaceResults = listOf(ManualRaceRecord("2026-02-01", 10_000.0, 2_700.0)),
                            injuryReports = listOf(InjuryReportRecord("2026-02-10", "Sore calf", resolvedOn = "2026-02-14")),
                            rejectedFingerprints = setOf("rule-3:abc123"),
                        ),
                ),
            plans =
                mapOf(
                    "700" to
                        PlanRecord(
                            folderId = 700,
                            ownerId = "i900001",
                            athleteId = "i900002",
                            method = "DANIELS",
                            raceDate = "2026-05-03",
                            raceDistanceMeters = 21_097.5,
                            requestedStartDate = "2026-01-05",
                            runsPerWeek = 5,
                            peakCeiling = 64_373.76,
                            basis =
                                ProgressionBasisRecord(
                                    48_280.32,
                                    64_373.76,
                                    recentInjury = true,
                                    16_093.44,
                                    currentVolumeEdited = true,
                                ),
                            goalTimeSec = 3_151,
                            goalBeforeLayoff = GoalBeforeLayoffRecord("2026-03-04", 3_120),
                        ),
                ),
        )

    @Test
    fun `a missing file loads defaults`() {
        assertEquals(AppPreferences(), PreferencesStore(file).load())
    }

    @Test
    fun `saved preferences load back unchanged in a new store and leave no temp file`() {
        PreferencesStore(file).save(populated)

        assertEquals(populated, PreferencesStore(file).load())
        assertEquals(listOf(file), file.parent.listDirectoryEntries())
    }

    @Test
    fun `update saves and returns the transformed preferences`() {
        val store = PreferencesStore(file)
        store.save(populated)

        val updated = store.update { it.copy(coachedAthleteIds = it.coachedAthleteIds + "i900004") }

        assertEquals(listOf("i900002", "i900003", "i900004"), updated.coachedAthleteIds)
        assertEquals(updated, PreferencesStore(file).load())
    }

    @Test
    fun `an away period's dates, availability, max minutes and note load back as saved (AC 1)`() {
        val periods =
            listOf(
                AwayPeriodRecord("2027-03-10", "2027-03-12", "LIMITED", maxMinutes = 45, note = "Conference"),
                AwayPeriodRecord("2027-04-01", "2027-04-01"),
            )
        PreferencesStore(file).save(AppPreferences(athletes = mapOf("i900002" to AthleteSettings(awayPeriods = periods))))

        assertEquals(
            periods,
            PreferencesStore(file)
                .load()
                .athletes
                .getValue("i900002")
                .awayPeriods
                .map { it.copy(id = null) },
        )
        // A stored period without an availability key, or any optional key, loads as Unavailable with no cap or note.
        file.writeText("""{"athletes": {"i900002": {"awayPeriods": [{"first": "2027-04-01", "last": "2027-04-02"}]}}}""")
        assertEquals(
            listOf(AwayPeriodRecord("2027-04-01", "2027-04-02", "UNAVAILABLE", maxMinutes = null, note = null)),
            PreferencesStore(file)
                .load()
                .settings("i900002")
                .awayPeriods
                .map { it.copy(id = null) },
        )
    }

    @Test
    fun `away periods stored without ids get one on every load, the same each time, which the next write stores`() {
        Files.createDirectories(file.parent)
        file.writeText(
            """{"athletes": {"i900002": {"awayPeriods": [
                {"first": "2027-04-01", "last": "2027-04-02"}, {"first": "2027-05-01", "last": "2027-05-02"}]}}}""",
        )
        val store = PreferencesStore(file)
        val ids =
            store
                .load()
                .settings("i900002")
                .awayPeriods
                .map { it.id }

        assertTrue(ids.all { it != null })
        assertEquals(2, ids.toSet().size)
        assertEquals(
            ids,
            store
                .load()
                .settings("i900002")
                .awayPeriods
                .map { it.id },
        )
        // Deleting the first period keeps the second's id, and the write stores it.
        store.updateAthlete("i900002") { it.copy(awayPeriods = it.awayPeriods.drop(1)) }
        assertEquals(
            ids.drop(1),
            store
                .load()
                .settings("i900002")
                .awayPeriods
                .map { it.id },
        )
        assertTrue(ids[1]!! in file.readText())
        // A stored id is kept as it is.
        file.writeText("""{"athletes": {"i900002": {"awayPeriods": [{"first": "2027-04-01", "last": "2027-04-02", "id": "kept"}]}}}""")
        assertEquals(
            listOf("kept"),
            store
                .load()
                .settings("i900002")
                .awayPeriods
                .map { it.id },
        )
    }

    @Test
    fun `updateAthlete saves one athlete's settings from the defaults and returns them, leaving the others alone`() {
        val store = PreferencesStore(file)
        store.save(AppPreferences(athletes = mapOf("i900002" to AthleteSettings(volumeCeilingMeters = 80_000.0))))

        val saved = store.updateAthlete("i900003") { it.copy(hardEffortActivityIds = setOf("a1")) }

        assertEquals(AthleteSettings(hardEffortActivityIds = setOf("a1")), saved)
        assertEquals(saved, PreferencesStore(file).load().settings("i900003"))
        assertEquals(80_000.0, PreferencesStore(file).load().settings("i900002").volumeCeilingMeters)
        assertEquals(AthleteSettings(), PreferencesStore(file).load().settings("i900004"))
    }

    @Test
    fun `a file written before away periods loads with none, and saving it again keeps every field it had (AC 7)`() {
        Files.createDirectories(file.parent)
        val legacy =
            """
            {"ownerAthleteId": "i900001", "coachedAthleteIds": ["i900002"],
             "athletes": {"i900002": {"volumeCeilingMeters": 80000.0, "hardEffortActivityIds": ["a17"],
                                      "injuryReports": [{"startDate": "2026-02-10", "note": "Sore calf"}],
                                      "rejectedFingerprints": ["rule-3:abc123"]}},
             "plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                               "requestedStartDate": "2026-01-05", "goalTimeSec": 3151, "origin": "GENERATED"}},
             "athleteNames": {"i900002": "Sam"},
             "display": {"units": "KILOMETRES", "theme": "DARK"}}
            """.trimIndent()
        file.writeText(legacy)

        val loaded = PreferencesStore(file).load()
        PreferencesStore(file).save(loaded)

        val settings = loaded.athletes.getValue("i900002")
        assertEquals(emptyList(), settings.awayPeriods)
        assertEquals(80_000.0, settings.volumeCeilingMeters)
        assertEquals(setOf("rule-3:abc123"), settings.rejectedFingerprints)
        assertEquals(3_151, loaded.plans.getValue("700").goalTimeSec)
        assertEquals(DisplayPrefs("KILOMETRES", "DARK"), loaded.display)
        assertEquals(loaded, PreferencesStore(file).load())
        assertContainsAll(Json.parseToJsonElement(legacy), Json.parseToJsonElement(file.readText()), "")
    }

    /** Every field of [expected], at any depth, is in [actual] with the same value. */
    private fun assertContainsAll(
        expected: JsonElement,
        actual: JsonElement?,
        path: String,
    ) {
        if (expected is JsonObject && actual is JsonObject) {
            expected.forEach { (key, value) -> assertContainsAll(value, actual[key], "$path.$key") }
        } else {
            assertEquals(expected, actual, path)
        }
    }

    @Test
    fun `a record with every intent field and a remembered race distance load back equal, a null cap included (AC 186, 188)`() {
        val record =
            PlanRecord(
                folderId = 720,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "SINGLES",
                requestedStartDate = "2027-03-10",
                runsPerWeek = 5,
                raceDate = "2027-03-07",
                raceDistanceMeters = 21_097.5,
                peakCeiling = 25_200.0,
                basis = ProgressionBasisRecord(21_600.0),
                planType = "POST_RACE",
                downWeekEvery = 4,
                downWeekIndexes = listOf(5, 10),
                replacedLongestRuns = mapOf(5 to 5_400.0, 10 to 6_000.0),
                stretches =
                    listOf(
                        StretchRecord("2027-03-20", "2027-03-26", "UNAVAILABLE"),
                        StretchRecord("2027-04-02", "2027-04-03", "LIMITED", capSec = 2_700),
                        StretchRecord("2027-04-04", "2027-04-04", "LIMITED"),
                    ),
                limitedWeekdays = mapOf("THURSDAY" to null, "TUESDAY" to 1_800),
                runDays = listOf("MONDAY", "TUESDAY", "THURSDAY", "SATURDAY", "SUNDAY"),
                longRunDay = "SUNDAY",
                levels = WeekLevelsRecord(21_600.0, listOf(21_600.0, 21_600.0, 22_200.0)),
                revisedFrom = 700,
                realignedLayoff = DateRangeRecord("2027-03-20", "2027-03-26"),
                postRaceVolume = 21_600.0,
            )
        val choice = RaceDistanceChoiceRecord(10_000.0, eventId = 101)
        val prefs =
            AppPreferences(
                athletes = mapOf("i900002" to AthleteSettings(raceDistanceChoice = choice)),
                plans =
                    mapOf(
                        "720" to record,
                    ),
            )

        PreferencesStore(file).save(prefs)

        assertTrue(file.readText().contains("\"THURSDAY\": null"), file.readText())
        assertEquals(prefs, PreferencesStore(file).load())
        assertEquals(choice, PreferencesStore(file).load().settings("i900002").raceDistanceChoice)
        assertNull(PreferencesStore(file).load().settings("i900003").raceDistanceChoice)
    }

    @Test
    fun `a record and settings from before intents load as a Race plan with down weeks Off and no remembered distance (AC 187, 188)`() {
        Files.createDirectories(file.parent)
        file.writeText(
            """
            {"athletes": {"i900002": {"volumeCeilingMeters": 80000.0}},
             "plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                               "raceDate": "2026-05-03", "raceDistanceMeters": 21097.5, "requestedStartDate": "2026-01-05",
                               "runsPerWeek": 5, "origin": "GENERATED"}}}
            """.trimIndent(),
        )

        val loaded = PreferencesStore(file).load()
        val record = loaded.plans.getValue("700")

        assertEquals(
            PlanRecord(
                folderId = 700,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                raceDate = "2026-05-03",
                raceDistanceMeters = 21_097.5,
                requestedStartDate = "2026-01-05",
                runsPerWeek = 5,
            ),
            record,
        )
        assertEquals("RACE", record.planType)
        assertNull(record.downWeekEvery)
        assertTrue(record.downWeekIndexes.isEmpty() && record.stretches.isEmpty() && record.limitedWeekdays.isEmpty())
        assertNull(record.levels)
        assertNull(record.realignedLayoff)
        assertNull(loaded.settings("i900002").raceDistanceChoice)
    }

    @Test
    fun `records written by the builds that first stored intents load in today's shape (AC 186, 187)`() {
        Files.createDirectories(file.parent)
        // 700 as d095f33 wrote a Post-race plan; 701 as 4ccd8df wrote a realigned Race plan; 702 with halves of pairs.
        file.writeText(
            """
            {"plans": {
              "700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "SINGLES",
                      "requestedStartDate": "2027-03-08", "runsPerWeek": 5, "origin": "GENERATED", "planType": "POST_RACE",
                      "awayStretches": [{"first": "2027-03-20", "last": "2027-03-26", "availability": "UNAVAILABLE"},
                                        {"first": "2027-04-02", "last": "2027-04-03", "availability": "LIMITED", "capSec": 2700}],
                      "limitedWeekdays": {"THURSDAY": null}, "runDays": ["MONDAY", "WEDNESDAY", "SUNDAY"], "longRunDay": "SUNDAY",
                      "weekLevels": [21600.0, 22200.0], "levelBeforeWeek1": 21000.0,
                      "postRaceDate": "2027-03-07", "postRaceDistanceMeters": 21097.5, "postRaceVolume": 21600.0},
              "701": {"folderId": 701, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                      "raceDate": "2027-06-05", "raceDistanceMeters": 42195.0, "requestedStartDate": "2027-03-08",
                      "origin": "GENERATED", "planType": "RACE", "downWeekEvery": 4, "downWeekIndexes": [3],
                      "stretches": [{"first": "2027-04-02", "last": "2027-04-02", "availability": "LIMITED"}],
                      "awayStretches": [{"first": "2027-03-20", "last": "2027-03-26", "availability": "UNAVAILABLE"}],
                      "weekLevels": [80000.0], "levelBeforeWeek1": 78000.0, "revisedFrom": 690,
                      "realignedLayoffFirst": "2027-03-20", "realignedLayoffLast": "2027-03-26"},
              "702": {"folderId": 702, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                      "requestedStartDate": "2027-03-08", "origin": "GENERATED",
                      "weekLevels": [80000.0], "levelBeforeWeek1": null, "realignedLayoffFirst": "2027-03-20"}
            }}
            """.trimIndent(),
        )

        val plans = PreferencesStore(file).load().plans

        assertEquals(
            PlanRecord(
                folderId = 700,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "SINGLES",
                raceDate = "2027-03-07",
                raceDistanceMeters = 21_097.5,
                requestedStartDate = "2027-03-08",
                runsPerWeek = 5,
                planType = "POST_RACE",
                stretches =
                    listOf(
                        StretchRecord("2027-03-20", "2027-03-26", "UNAVAILABLE"),
                        StretchRecord("2027-04-02", "2027-04-03", "LIMITED", capSec = 2_700),
                    ),
                limitedWeekdays = mapOf("THURSDAY" to null),
                runDays = listOf("MONDAY", "WEDNESDAY", "SUNDAY"),
                longRunDay = "SUNDAY",
                levels = WeekLevelsRecord(21_000.0, listOf(21_600.0, 22_200.0)),
                postRaceVolume = 21_600.0,
            ),
            plans.getValue("700"),
        )
        assertNull(plans.getValue("700").goalRaceDate, "a Post-race plan's race is no goal race")
        assertEquals(
            PlanRecord(
                folderId = 701,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                raceDate = "2027-06-05",
                raceDistanceMeters = 42_195.0,
                requestedStartDate = "2027-03-08",
                planType = "RACE",
                downWeekEvery = 4,
                downWeekIndexes = listOf(3),
                // A record holding today's key keeps it over the older one.
                stretches = listOf(StretchRecord("2027-04-02", "2027-04-02", "LIMITED")),
                levels = WeekLevelsRecord(78_000.0, listOf(80_000.0)),
                revisedFrom = 690,
                realignedLayoff = DateRangeRecord("2027-03-20", "2027-03-26"),
            ),
            plans.getValue("701"),
        )
        assertEquals("2027-06-05", plans.getValue("701").goalRaceDate)
        // Half a pair was never read, so it loads as neither.
        assertNull(plans.getValue("702").levels)
        assertNull(plans.getValue("702").realignedLayoff)

        PreferencesStore(file).save(PreferencesStore(file).load())
        assertEquals(plans, PreferencesStore(file).load().plans, "saved again in today's shape")
    }

    @Test
    fun `a stored plan record without an origin is generated only when it has the plan writer's requested start date`() {
        Files.createDirectories(file.parent)
        file.writeText(
            """
            {"plans": {
              "700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                      "raceDate": "2026-05-03", "raceDistanceMeters": 21097.5, "requestedStartDate": "2026-01-05", "runsPerWeek": 5},
              "701": {"folderId": 701, "ownerId": "i900001", "athleteId": "i900002", "method": "SINGLES"},
              "702": {"folderId": 702, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "requestedStartDate": null}
            }}
            """.trimIndent(),
        )

        val plans = PreferencesStore(file).load().plans

        assertEquals(PlanOrigin.GENERATED, plans.getValue("700").origin)
        assertEquals(PlanOrigin.EXTERNAL, plans.getValue("701").origin)
        assertEquals(PlanOrigin.EXTERNAL, plans.getValue("702").origin)
        assertFalse(plans.getValue("700").external)
        assertTrue(plans.getValue("701").external)
        // Records from before the peak ceiling and basis were stored load without them (SPEC AC 147).
        assertNull(plans.getValue("700").peakCeiling)
        assertNull(plans.getValue("700").basis)
        // And records from before goals were stored load with none (SPEC AC 83).
        assertNull(plans.getValue("700").goalTimeSec)
        assertNull(plans.getValue("700").goalBeforeLayoff)
    }

    @Test
    fun `a moved event is kept with its athlete and read only for that athlete among their own event ids`() {
        val record =
            PlanRecord(
                folderId = 720,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                movedEvents =
                    mapOf(
                        1L to MovedEventRecord(10, "i900002"),
                        2L to MovedEventRecord(20, "i900003"),
                        3L to MovedEventRecord(30, "i900002"),
                    ),
            )
        PreferencesStore(file).save(AppPreferences(plans = mapOf("720" to record)))

        val loaded = PreferencesStore(file).load().plans.getValue("720")
        assertEquals(record, loaded)
        // Event 3 is not in the athlete's read, and event 2 is on another athlete's calendar.
        assertEquals(mapOf(1L to 10L), loaded.movedEventsOf("i900002", listOf(1L, 2L)))
        assertEquals(mapOf(2L to 20L), loaded.movedEventsOf("i900003", listOf(1L, 2L, 3L)))
    }

    @Test
    fun `a moved event stored with no athlete, by a development build, loads as no mapping`() {
        Files.createDirectories(file.parent)
        file.writeText(
            """
            {"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
              "origin": "GENERATED", "movedEvents": {"9002": 3002, "9003": {"workoutId": 3003, "athleteId": "i900002"}}}}}
            """.trimIndent(),
        )

        assertEquals(
            mapOf(9003L to MovedEventRecord(3003, "i900002")),
            PreferencesStore(file)
                .load()
                .plans
                .getValue("720")
                .movedEvents,
        )
    }

    @Test
    fun `move AC 112 a record from before moves loads with no moved workouts, deviations or events, and saves every field again`() {
        Files.createDirectories(file.parent)
        val legacy =
            """
            {"plans": {
              "700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                      "raceDate": "2027-03-28", "raceDistanceMeters": 21097.5, "requestedStartDate": "2026-12-09",
                      "runsPerWeek": 5, "origin": "GENERATED", "taperWeeks": 3, "downWeekIndexes": [3]},
              "701": {"folderId": 701, "ownerId": "i900001", "athleteId": "i900003", "method": "SINGLES", "origin": "EXTERNAL"}
            }}
            """.trimIndent()
        file.writeText(legacy)

        val plans = PreferencesStore(file).load().plans

        for (record in plans.values) {
            assertTrue(record.movedWorkouts.isEmpty() && record.acceptedDeviations.isEmpty() && record.movedEvents.isEmpty(), "$record")
        }
        assertEquals(3, plans.getValue("700").taperWeeks)
        PreferencesStore(file).save(PreferencesStore(file).load())
        assertEquals(plans, PreferencesStore(file).load().plans)
        val saved = Json.parseToJsonElement(file.readText()) as JsonObject
        val before = Json.parseToJsonElement(legacy) as JsonObject
        for (id in listOf("700", "701")) {
            val fields = (saved["plans"] as JsonObject)[id] as JsonObject
            val old = (before["plans"] as JsonObject)[id] as JsonObject
            assertEquals(old, JsonObject(fields.filterKeys { it in old }), "every field it had, as it was")
        }
    }

    @Test
    fun `too-hard COR-1 a record's build peak, none included, loads back as saved, and one from before it loads without it`() {
        val records =
            listOf(0.0, 64_373.76).associate { peak ->
                "${peak.toInt()}" to
                    PlanRecord(folderId = 730, ownerId = "i900001", athleteId = "i900002", method = "DANIELS", buildPeakWeek = peak)
            }
        PreferencesStore(file).save(AppPreferences(plans = records))
        assertEquals(records, PreferencesStore(file).load().plans)

        file.writeText("""{"plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS"}}}""")
        assertNull(
            PreferencesStore(file)
                .load()
                .plans
                .getValue("700")
                .buildPeakWeek,
        )
    }

    @Test
    fun `move AC 109 and 110 a record's moved workouts and accepted deviations load back as saved`() {
        val record =
            PlanRecord(
                folderId = 720,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                movedWorkouts = mapOf(3001L to "2026-12-09", 3002L to "2026-12-08"),
                acceptedDeviations =
                    listOf(
                        AcceptedDeviationRecord(3001, "2026-12-09", "Back-to-back hard days", reason = "Track night moved"),
                        AcceptedDeviationRecord(3002, "2026-12-08", "Long run within its share of each week", "2026-12-07", "Short week"),
                    ),
            )
        PreferencesStore(file).save(AppPreferences(plans = mapOf("720" to record)))

        assertEquals(record, PreferencesStore(file).load().plans.getValue("720"))
    }

    @Test
    fun `availability AC 106 and 107 a record's deletions load back as saved, a record from before has none, a malformed one is dropped`() {
        val record =
            PlanRecord(
                folderId = 720,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                deletedWorkouts =
                    mapOf(
                        3001L to DeletedWorkoutRecord("2026-12-09", "i900002", 9001, DeletionState.COMPLETE),
                        3002L to DeletedWorkoutRecord("2026-12-10", "i900002", 9002, DeletionState.PENDING),
                    ),
            )
        PreferencesStore(file).save(AppPreferences(plans = mapOf("720" to record)))
        assertEquals(record, PreferencesStore(file).load().plans.getValue("720"))

        file.writeText(
            """
            {"plans": {
              "700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS"},
              "720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "origin": "GENERATED",
                "deletedWorkouts": {
                  "3001": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "EVENT_REMOVED"},
                  "x": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "COMPLETE"},
                  "3002": {"date": "2026-12-10", "athleteId": "i900002", "eventId": "9002", "state": "COMPLETE"},
                  "3003": {"date": "2026-12-11", "athleteId": "i900002", "eventId": 9003, "state": "GONE"},
                  "3004": {"date": "2026-12-12", "eventId": 9004, "state": "COMPLETE"},
                  "3005": "not a deletion"
                }}},
             "athleteNames": {"i900002": "Bea"}}
            """.trimIndent(),
        )

        val prefs = PreferencesStore(file).load()

        assertEquals(emptyMap(), prefs.plans.getValue("700").deletedWorkouts)
        assertEquals(
            mapOf(3001L to DeletedWorkoutRecord("2026-12-09", "i900002", 9001, DeletionState.EVENT_REMOVED)),
            prefs.plans.getValue("720").deletedWorkouts,
        )
        assertEquals("Bea", prefs.athleteNames["i900002"])
    }

    @Test
    fun `availability SEC-2 a deletion whose date does not read as one is dropped, as is a malformed deviation it accepts`() {
        Files.createDirectories(file.parent)
        file.writeText(
            """
            {"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "origin": "GENERATED",
              "deletedWorkouts": {
                "3001": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "PENDING",
                  "accepted": [
                    {"workoutId": 3002, "date": "2026-12-10", "label": "Limited day", "reason": "Deleted workout"},
                    {"workoutId": "3003", "date": "2026-12-10", "label": "Limited day", "reason": "Id as text"}
                  ]},
                "3002": {"date": "", "athleteId": "i900002", "eventId": 9002, "state": "EVENT_REMOVED"},
                "3003": {"date": "2026-13-40", "athleteId": "i900002", "eventId": 9003, "state": "EVENT_REMOVED"},
                "3004": {"date": "2026-12-12", "athleteId": "i900002", "eventId": 9004, "state": "PENDING", "accepted": "none"}
              }}},
             "athleteNames": {"i900002": "Bea"}}
            """.trimIndent(),
        )

        val prefs = PreferencesStore(file).load()

        assertEquals(
            mapOf(
                3001L to
                    DeletedWorkoutRecord(
                        "2026-12-09",
                        "i900002",
                        9001,
                        DeletionState.PENDING,
                        listOf(AcceptedDeviationRecord(3002, "2026-12-10", "Limited day", reason = "Deleted workout")),
                    ),
            ),
            prefs.plans.getValue("720").deletedWorkouts,
        )
        assertEquals("Bea", prefs.athleteNames["i900002"])
    }

    @Test
    fun `a malformed moved workout or accepted deviation is left out, and the rest of the file loads`() {
        Files.createDirectories(file.parent)
        file.writeText(
            """
            {"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
              "origin": "GENERATED", "movedWorkouts": {"3001": "2026-12-09", "x": "2026-12-10", "3003": 4},
              "acceptedDeviations": [
                {"workoutId": 3001, "date": "2026-12-09", "label": "Limited day", "reason": "Kept short"},
                {"workoutId": "3002", "date": "2026-12-09", "label": "Limited day", "reason": "Id as text"},
                {"workoutId": 3003, "date": "2026-12-09", "label": "Limited day"},
                {"workoutId": 3004, "date": "2026-12-09", "label": "Limited day", "reason": "Bad week", "weekMonday": 7},
                "not a deviation"
              ]}},
             "athleteNames": {"i900002": "Bea"}}
            """.trimIndent(),
        )

        val prefs = PreferencesStore(file).load()
        val record = prefs.plans.getValue("720")

        assertEquals(mapOf(3001L to "2026-12-09"), record.movedWorkouts)
        assertEquals(listOf(AcceptedDeviationRecord(3001, "2026-12-09", "Limited day", reason = "Kept short")), record.acceptedDeviations)
        assertEquals("Bea", prefs.athleteNames["i900002"])
    }

    @Test
    fun `move C a deviation's rule targets load back as saved, and one with malformed targets is left out`() {
        val targeted = AcceptedDeviationRecord(3001, "2026-12-09", "Limited day", null, "Kept short", mapOf(3003L to "2026-12-13"))
        PreferencesStore(file).save(
            AppPreferences(plans = mapOf("720" to PlanRecord(720, "i900001", "i900002", "DANIELS", acceptedDeviations = listOf(targeted)))),
        )
        assertEquals(
            listOf(targeted),
            PreferencesStore(file)
                .load()
                .plans
                .getValue("720")
                .acceptedDeviations,
        )

        file.writeText(
            """
            {"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
              "origin": "GENERATED", "acceptedDeviations": [
                {"workoutId": 3001, "date": "2026-12-09", "label": "Limited day", "reason": "Kept short", "targets": {"3003": "2026-12-13"}},
                {"workoutId": 3002, "date": "2026-12-09", "label": "Limited day", "reason": "Bad id", "targets": {"x": "2026-12-13"}},
                {"workoutId": 3004, "date": "2026-12-09", "label": "Limited day", "reason": "Bad date", "targets": {"3003": 13}},
                {"workoutId": 3005, "date": "2026-12-09", "label": "Limited day", "reason": "Not a map", "targets": [3003]}
              ]}}}
            """.trimIndent(),
        )
        assertEquals(
            listOf(targeted),
            PreferencesStore(file)
                .load()
                .plans
                .getValue("720")
                .acceptedDeviations,
        )
    }

    @Test
    fun `a stored origin is always written and read back as stored, whatever the record's other fields`() {
        val generated = PlanRecord(folderId = 710, ownerId = "i900001", athleteId = "i900002", method = "DANIELS")
        val external =
            PlanRecord(
                folderId = 711,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                requestedStartDate = "2026-01-05",
                origin = PlanOrigin.EXTERNAL,
            )
        PreferencesStore(file).save(AppPreferences(plans = mapOf("710" to generated, "711" to external)))

        assertEquals(2, Regex("\"origin\"").findAll(file.readText()).count(), file.readText())
        assertEquals(mapOf("710" to generated, "711" to external), PreferencesStore(file).load().plans)
    }

    // AC 19, preferences half. Step 1.2 has no code path that copies athlete data into preferences (the connect
    // flow arrives in Step 1.7), so these pin what can be pinned now: the model cannot hold the key, and preferences
    // filled from a client-fetched athlete never persist it.
    @Test
    fun `the preferences model has no field that could hold the api key or a raw payload`() {
        val descriptors = mutableListOf<Pair<String, SerialDescriptor>>()
        AppPreferences.serializer().descriptor.walk("AppPreferences", descriptors)

        val fieldNames =
            descriptors.filter { (_, d) -> d.kind == StructureKind.CLASS }.flatMap { (_, d) -> List(d.elementsCount, d::getElementName) }
        assertTrue("ownerAthleteId" in fieldNames && "rejectedFingerprints" in fieldNames, fieldNames.toString())
        fieldNames.forEach { assertFalse(Regex("(?i)api|key|secret|token|credential").containsMatchIn(it), it) }
        descriptors.forEach { (path, d) ->
            assertTrue(d.kind is PrimitiveKind || d.kind is StructureKind, "$path is ${d.kind}, which can hold arbitrary JSON")
        }
    }

    @Test
    fun `preferences filled from an athlete payload with icu_api_key never contain the key`() =
        runTest {
            val server = FakeIntervalsServer()
            val payload = """{"id":"i900002","name":"Test Runner","icu_api_key":"$TEST_API_KEY"}"""
            server.onJson(HttpMethod.Get, "/athlete/i900002", body = payload)
            val athlete = testClient(server).getAthlete("i900002")

            PreferencesStore(file).save(populated.copy(coachedAthleteIds = listOf(athlete.id)))

            val text = file.readText()
            assertTrue(text.contains("i900002"), text)
            assertFalse(text.contains("icu_api_key"), text)
            assertFalse(text.contains(TEST_API_KEY), text)
            assertEquals(listOf(athlete.id), PreferencesStore(file).load().coachedAthleteIds)
        }

    @Test
    fun `concurrent updates on one store lose no write`() {
        val store = PreferencesStore(file)
        val threads =
            (1..8).map { t ->
                thread {
                    repeat(25) { i -> store.update { it.copy(coachedAthleteIds = it.coachedAthleteIds + "i$t-$i") } }
                }
            }
        threads.forEach { it.join() }

        val ids = store.load().coachedAthleteIds
        assertEquals(200, ids.toSet().size)
    }

    @Test
    fun `the default app data directory is an absolute per-user RunningCoach directory`() {
        val appDir = defaultAppDataDir()

        assertTrue(appDir.isAbsolute, appDir.toString())
        assertEquals("RunningCoach", appDir.fileName.toString())
    }

    @Test
    fun `the app data directory follows each OS convention`() {
        val home = dir.resolve("home")
        val configured = dir.resolve("configured").toString()
        val env = mapOf("APPDATA" to configured, "XDG_CONFIG_HOME" to configured)

        assertEquals(home.resolve("Library/Application Support/RunningCoach"), defaultAppDataDir("Mac OS X", home, env::get))
        assertEquals(dir.resolve("configured/RunningCoach"), defaultAppDataDir("Windows 11", home, env::get))
        assertEquals(dir.resolve("configured/RunningCoach"), defaultAppDataDir("Linux", home, env::get))
        assertEquals(home.resolve("AppData/Roaming/RunningCoach"), defaultAppDataDir("Windows 11", home) { null })
        assertEquals(home.resolve(".config/RunningCoach"), defaultAppDataDir("Linux", home) { null })
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "  ", "relative/config", "."])
    fun `an empty or relative directory variable falls back to the home-based default`(value: String) {
        val home = dir.resolve("home")
        val env = mapOf("APPDATA" to value, "XDG_CONFIG_HOME" to value)

        assertEquals(home.resolve("AppData/Roaming/RunningCoach"), defaultAppDataDir("Windows 11", home, env::get))
        assertEquals(home.resolve(".config/RunningCoach"), defaultAppDataDir("Linux", home, env::get))
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun SerialDescriptor.walk(
        path: String,
        out: MutableList<Pair<String, SerialDescriptor>>,
    ) {
        out += path to this
        elementDescriptors.forEachIndexed { i, child -> child.walk("$path.${getElementName(i)}", out) }
    }
}
