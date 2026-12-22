package com.runningcoach.domain

import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.AwayPeriodRecord
import com.runningcoach.data.DateRangeRecord
import com.runningcoach.data.DeletedWorkoutRecord
import com.runningcoach.data.DeletionState
import com.runningcoach.data.DisplayPrefs
import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.MovedEventRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.RaceDistanceChoiceRecord
import com.runningcoach.data.RetiredBasisFields
import com.runningcoach.data.RunVolumeRecord
import com.runningcoach.data.SharedPlanDetailsBaseline
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.WeekLevelsRecord
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Golden strict record formats for the Rust `record_formats` tests: one row per payload, `name`, `kind` (`browser`
 * or `details`), the payload, and the canonical payload Kotlin re-encodes it to, or `-` for one Kotlin rejects.
 *
 * `browser` rows follow `BrowserPreferencesCodec` (wasmJsMain, so not reachable from desktopTest): the same
 * `Json { encodeDefaults = true }` encode, and its decode's exact re-encode check. `details` rows are the payload of
 * `PlanDetailsBlock.descriptionFor`, read back through `PlanDetailsBlock.read` for folder 42.
 */
object RecordFormatExporter {
    private val json = Json { encodeDefaults = true }
    private const val START = "<!-- runningcoach:v1\n"
    private const val END = "\n/runningcoach -->"

    fun export(path: Path) {
        val rows = mutableListOf("# name\tkind\tpayload\tcanonical")
        fun browser(
            name: String,
            payload: String,
        ) {
            rows += "$name\tbrowser\t$payload\t${browserCanonical(payload) ?: "-"}"
        }

        fun details(
            name: String,
            payload: String,
        ) {
            rows += "$name\tdetails\t$payload\t${detailsCanonical(payload) ?: "-"}"
        }

        val simple = json.encodeToString(AppPreferences.serializer(), simplePreferences.withAwayPeriodIds())
        browser("simple", simple)
        val rich = json.encodeToString(AppPreferences.serializer(), richPreferences.withAwayPeriodIds())
        browser("rich", rich)
        val withBasis =
            json.encodeToString(
                AppPreferences.serializer(),
                simplePreferences.copy(
                    plans = simplePreferences.plans.mapValues { (_, plan) -> plan.copy(basis = ProgressionBasisRecord(16000.0, 6000.0)) },
                ),
            )
        browser("basis", withBasis)
        val retired = retired(withBasis)
        browser("basis-retired", retired)
        browser("reject-retired-int", retired.replace("16000.0", "16000"))
        browser("reject-retired-space", retired.replace(",\"recentInjury\":false", ",\"recentInjury\":false "))
        val moved = "\"movedEvents\":{\"9\":{\"workoutId\":10,\"athleteId\":\"i2\"}}"
        check(moved in simple) { simple }
        browser("reject-malformed-moved", simple.replace(moved, "\"movedEvents\":{\"9\":10}"))
        browser("reject-duplicate", simple.replaceFirst("{", "{\"plans\":{},"))
        browser("reject-missing", simple.replace(moved, "\"movedEvents\":{}").replace("\"movedEvents\":{},", ""))
        browser("reject-unknown", simple.replaceFirst("{", "{\"futureField\":1,"))
        browser("sorted-athletes", sortedAthletes(rich))

        val baseline = payload(PlanRecord(42, "i1", "i2", "DANIELS"))
        details("baseline", baseline)
        details("shared", payload(sharedRecord))
        details("rich", payload(richPlan.copy(folderId = 42, ownerId = "i1")))
        val anchored = payload(anchorRecord)
        details("anchor", anchored)
        val basisPayload = payload(sharedRecord.copy(basis = ProgressionBasisRecord(16000.0, recentLongestRun = 6000.0)))
        details("basis", basisPayload)
        details("basis-retired", retired(basisPayload))
        details("reject-retired-int", retired(basisPayload).replace("16000.0", "16000"))
        details("legacy-default-filled", legacyDefaultFilled(anchorRecord))
        val vdot = anchorRecord.fitnessAnchor!!.vdot
        details("reject-vdot", anchored.replace("\"vdot\":$vdot", "\"vdot\":${vdot + 1}"))
        details("reject-unknown", anchored.replace("\"fitnessAnchor\":", "\"futureField\":null,\"fitnessAnchor\":"))
        details("reject-missing", baseline.replace("\"raceDate\":null,", ""))
        details("reject-int-float", payload(sharedRecord.copy(replacedVolumes = mapOf(-1 to 25.0))).replace("25.0", "25"))

        rows.forEach { check('\n' !in it) { it } }
        Files.write(path, rows.joinToString("\n").plus("\n").toByteArray(StandardCharsets.UTF_8))
    }

    private fun browserCanonical(payload: String): String? =
        try {
            val preferences = json.decodeFromString(AppPreferences.serializer(), payload)
            val canonical = json.encodeToString(AppPreferences.serializer(), preferences)
            val exact =
                canonical == payload ||
                    RetiredBasisFields.canonicalButRetired(json, json.encodeToJsonElement(AppPreferences.serializer(), preferences), payload)
            if (exact) canonical else null
        } catch (_: Exception) {
            null
        }

    private fun detailsCanonical(payload: String): String? {
        val description = "Created by RunningCoach.\n$START$payload$END"
        val found = PlanDetailsBlock.read(description, "i1", "i2", 42) as? PlanDetailsRead.Found ?: return null
        return payload(found.record)
    }

    private fun payload(record: PlanRecord): String {
        val description = PlanDetailsBlock.descriptionFor(record, null)
        val start = description.indexOf(START) + START.length
        return description.substring(start, description.indexOf(END, start))
    }

    /** The previous default-filled v1 encoding: every field the record encodes with defaults, shared ones only. */
    private fun legacyDefaultFilled(record: PlanRecord): String {
        val canonical = json.parseToJsonElement(payload(record)) as kotlinx.serialization.json.JsonObject
        val full = json.encodeToJsonElement(PlanRecord.serializer(), record) as kotlinx.serialization.json.JsonObject
        val filled = full.filterKeys { it in canonical.keys || it == "volumeCeilingSeconds" || it == "danielsMaxRunMeters" }
        return json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), kotlinx.serialization.json.JsonObject(filled))
    }

    /** [text] as the encoder before 2026-12-15 wrote it: its basis holding established volume and recent injury. */
    private fun retired(text: String): String {
        val written = "\"basis\":{\"currentVolume\":16000.0,"
        check(written in text) { text }
        return text.replace(written, "$written\"establishedVolume\":20000.0,\"recentInjury\":false,")
    }

    /** [payload] with its athletes map re-ordered by key: still valid JSON, no longer the encoder's insertion order. */
    private fun sortedAthletes(payload: String): String {
        val tree = json.parseToJsonElement(payload) as kotlinx.serialization.json.JsonObject
        val athletes = tree.getValue("athletes") as kotlinx.serialization.json.JsonObject
        val sorted = kotlinx.serialization.json.JsonObject(athletes.toSortedMap())
        check(sorted.keys.toList() != athletes.keys.toList())
        return json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), kotlinx.serialization.json.JsonObject(tree + ("athletes" to sorted)))
    }

    private val simplePreferences =
        AppPreferences(
            ownerAthleteId = "i1",
            plans =
                mapOf(
                    "700" to
                        PlanRecord(
                            folderId = 700,
                            ownerId = "i1",
                            athleteId = "i2",
                            method = "DANIELS",
                            movedEvents = mapOf(9L to MovedEventRecord(10L, "i2")),
                            movedWorkouts = mapOf(10L to "2026-02-01"),
                            acceptedDeviations = listOf(AcceptedDeviationRecord(10, "2026-02-01", "rule", null, "reason")),
                            deletedWorkouts = mapOf(11L to DeletedWorkoutRecord("2026-02-02", "i2", 12L, DeletionState.PENDING)),
                        ),
                ),
        )

    private val anchorVdot =
        AnchorSelector.anchorVdot(AnchorCandidate(AnchorSource.MANUAL, LocalDate(2027, 1, 2), 5000.0, 1200.0, null))

    private val richPlan =
        PlanRecord(
            folderId = 900,
            ownerId = "i9",
            athleteId = "i2",
            method = "DANIELS",
            raceDate = "2027-05-01",
            raceDistanceMeters = 21097.5,
            requestedStartDate = "2027-01-04",
            runsPerWeek = 5,
            peakCeiling = 64000.0,
            basis =
                ProgressionBasisRecord(
                    30000.0,
                    recentLongestRun = 12000.0,
                    currentVolumeEdited = true,
                    recentRuns = listOf(RunVolumeRecord("2026-12-30", 8000.0), RunVolumeRecord("2026-12-28", 6500.5)),
                ),
            goalTimeSec = 5400,
            goalBeforeLayoff = GoalBeforeLayoffRecord("2027-02-01", 5300, "2027-02-07"),
            planType = "RACE",
            taperWeeks = 2,
            downWeekEvery = 4,
            downWeekIndexes = listOf(7, 3),
            replacedLongestRuns = mapOf(5 to 16000.0, -1 to 12000.0),
            replacedVolumes = mapOf(4 to 41000.0, -1 to 30000.0),
            stretches = listOf(StretchRecord("2027-02-01", "2027-02-07", "UNAVAILABLE"), StretchRecord("2027-03-01", "2027-03-03", "LIMITED", 1800)),
            limitedWeekdays = mapOf("WEDNESDAY" to 30, "MONDAY" to null),
            runCaps = mapOf("2027-03-02" to 5000.0, "2027-03-01" to 4000.0),
            runDays = listOf("TUESDAY", "THURSDAY", "SATURDAY", "SUNDAY", "FRIDAY"),
            longRunDay = "SUNDAY",
            levels = WeekLevelsRecord(30000.0, listOf(32000.0, 34000.0, 30000.0), leadIn = 31000.0, beforeLeadIn = 29000.0),
            revisedFrom = 600,
            realignedLayoff = DateRangeRecord("2027-02-01", "2027-02-07"),
            postRaceVolume = 20000.0,
            movedEvents = mapOf(19L to MovedEventRecord(20L, "i2"), 9L to MovedEventRecord(10L, "i2")),
            movedWorkouts = mapOf(20L to "2027-01-12", 10L to "2027-01-10"),
            acceptedDeviations =
                listOf(AcceptedDeviationRecord(10, "2027-01-10", "rule", "2027-01-04", "reason", mapOf(12L to "2027-01-12", 3L to "2027-01-06"))),
            buildPeakWeek = 60000.0,
            builtOn = "2027-01-01",
            pacesEstimated = true,
            distanceUnit = "KM",
            walksCounted = false,
            deletedWorkouts =
                mapOf(
                    31L to DeletedWorkoutRecord("2027-01-20", "i2", 32L, DeletionState.COMPLETE),
                    11L to
                        DeletedWorkoutRecord(
                            "2027-01-14",
                            "i2",
                            12L,
                            DeletionState.PENDING,
                            listOf(AcceptedDeviationRecord(13, "2027-01-15", "rule", null, "why")),
                        ),
                ),
            danielsMaxRunMeters = 22048.0,
            guardHeldWeeks = listOf(4, 2),
            volumeCeilingMeters = 70000.0,
            volumeCeilingMetersConfigured = true,
            volumeCeilingSecondsConfigured = true,
            fitnessAnchor = FitnessAnchorRecord("MANUAL", "2027-01-02", 5000.0, 1200.0, anchorVdot, projected = true),
            sharedDetailsPending = setOf("volumeCeilingMeters", "goal"),
            sharedDetailsBaseline = SharedPlanDetailsBaseline(5400, null, 70000.0, true, null, true),
            sharedDetailsNotice = true,
            browserHistoryStartedOn = "2027-01-01",
        )

    private val richPreferences =
        AppPreferences(
            ownerAthleteId = "i9",
            coachedAthleteIds = listOf("i5", "i2"),
            athletes =
                mapOf(
                    "i9" to
                        AthleteSettings(
                            volumeCeilingMeters = 80000.0,
                            hardEffortActivityIds = setOf("z7", "a1"),
                            manualRaceResults = listOf(ManualRaceRecord("2026-10-04", 10000.0, 2700.5)),
                            injuryReports = listOf(InjuryReportRecord("2026-11-01", "calf", "2026-11-15"), InjuryReportRecord("2026-12-20", "knee")),
                            rejectedFingerprints = setOf("rule-3:ffff", "rule-1:0000"),
                            awayPeriods =
                                listOf(
                                    AwayPeriodRecord("2027-02-01", "2027-02-07"),
                                    AwayPeriodRecord("2027-03-01", "2027-03-03", "LIMITED", 30, "trip", "b-id"),
                                ),
                            raceDistanceChoice = RaceDistanceChoiceRecord(21097.5, 77L),
                        ),
                    "i2" to AthleteSettings(volumeCeilingSeconds = 18000.0),
                ),
            plans = mapOf("900" to richPlan),
            athleteNames = mapOf("i9" to "Synthetic Runner", "i2" to "Sample Athlete"),
            display = DisplayPrefs(units = "KILOMETRES", theme = "DARK"),
            oauthSignIn = true,
        )

    /** The PlanDetailsBlockTest record: local history that never enters the block. */
    private val sharedRecord =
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

    private val anchorRecord =
        PlanRecord(
            folderId = 42,
            ownerId = "i1",
            athleteId = "i2",
            method = "DANIELS",
            fitnessAnchor = FitnessAnchorRecord(AnchorSource.MANUAL.name, "2027-01-02", 5000.0, 1200.0, anchorVdot),
        )
}
