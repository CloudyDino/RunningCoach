package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.DateRangeRecord
import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferencesStore
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.PlanGoalInput
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RaceWeekShape
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.defaultStartDate
import com.runningcoach.domain.schedule
import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.io.path.writeText
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A generated plan's record and the intent read back from it (SPEC AC 131, 184–187). */
class PlanRecordMappingTest {
    private val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY)

    @Test
    fun `Base, Maintenance and Post-race records store their type and no goal race, a Post-race record its own race (AC 131)`() {
        val method = DanielsMethod()
        val base = record(PlanFixtures.generate(athleteRequest(method).copy(goal = PlanGoalInput.Base(10))))
        val maintenance = record(PlanFixtures.generate(athleteRequest(method).copy(goal = PlanGoalInput.Maintenance)))
        val raceDay = start.minusDays(1)
        val postRace = record(PlanFixtures.generate(PlanFixtures.postRaceRequest(method, HALF_MARATHON_M)))

        assertEquals(listOf("BASE", "MAINTENANCE", "POST_RACE"), listOf(base, maintenance, postRace).map { it.planType })
        for (record in listOf(base, maintenance, postRace)) {
            assertNull(record.goalRaceDate, record.planType)
        }
        listOf(base, maintenance).forEach {
            assertEquals(listOf(null, null, null), listOf(it.raceDate, it.raceDistanceMeters, it.postRaceVolume))
        }
        assertEquals(raceDay.toString(), postRace.raceDate)
        assertEquals(HALF_MARATHON_M, postRace.raceDistanceMeters)
        assertEquals(PlanFixtures.athleteVolume(method), postRace.postRaceVolume)
    }

    @Test
    fun `a record stores every intent field the plan was built with, and the intent read back from it is the plan's (AC 185, 186)`() {
        val method = DanielsMethod()
        // A 3-day away stretch in week 6 and limited days with different caps in week 9, around a Thursday-limited pattern.
        val awayFirst = start.plusWeeks(5).plusDays(4)
        val limitedFirst = start.plusWeeks(8).plusDays(1)
        val availability =
            PlanAvailability(
                PlanFixtures.away(awayFirst..awayFirst.plusDays(2)).days +
                    PlanFixtures.away(limitedFirst..limitedFirst, availability = Availability.LIMITED, capSec = LIMITED_CAP_SEC).days +
                    PlanFixtures.away(limitedFirst.plusDays(1)..limitedFirst.plusDays(1), availability = Availability.LIMITED).days,
            )
        val request =
            athleteRequest(method).copy(
                downWeekEvery = 3,
                availability = availability,
                limitedWeekdays = mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to null),
            )
        val plan = PlanFixtures.generate(request)
        val spec = plan.spec
        val off = PlanGenerator.generate(spec.copy(downWeekEvery = null))
        val downWeeks = plan.weeks.filter { it.downWeek }.map { it.index }
        val step = ProgressionRule.perSessionStep(method.volumeUnit, plan.bands.e.fastSecPerMi)

        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE, revisedFrom = REPLACED_ID)
        // The capped limited day's cap in whole units, as the generator holds its run.
        val whole = ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
        val cap =
            (
                ProgressionRule.capVolume(LIMITED_CAP_SEC, method.volumeUnit, plan.bands.e.slowSecPerMi, DistanceUnit.MI) *
                    ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI) /
                    whole
            ).roundToInt() *
                whole

        assertTrue(downWeeks.isNotEmpty(), "the plan has down weeks")
        assertEquals(
            PlanRecord(
                folderId = FOLDER_ID,
                ownerId = OWNER,
                athleteId = ATHLETE,
                method = "DANIELS",
                raceDate = spec.raceDate.toString(),
                raceDistanceMeters = assertIs<PlanGoal.Race>(spec.goal).distanceM,
                requestedStartDate = spec.startDate.toJavaLocalDate().toString(),
                runsPerWeek = spec.runsPerWeek,
                peakCeiling = spec.volumeCeiling,
                basis = ProgressionBasisRecord(spec.currentVolume, recentLongestRun = spec.basis.recentLongestRun),
                planType = "RACE",
                // A 10K tapers in race week alone.
                taperWeeks = 0,
                downWeekEvery = 3,
                downWeekIndexes = downWeeks,
                replacedLongestRuns = downWeeks.associateWith { i -> off.workouts.filter { it.weekIndex == i }.maxOf { it.volume } },
                replacedVolumes = downWeeks.associateWith { i -> off.weeks[i].volume },
                stretches =
                    listOf(
                        StretchRecord(awayFirst.toString(), awayFirst.plusDays(2).toString(), "UNAVAILABLE"),
                        StretchRecord(limitedFirst.toString(), limitedFirst.toString(), "LIMITED", LIMITED_CAP_SEC),
                        StretchRecord(limitedFirst.plusDays(1).toString(), limitedFirst.plusDays(1).toString(), "LIMITED"),
                    ),
                limitedWeekdays = mapOf("THURSDAY" to null),
                // Only the capped limited day holds its run to a cap: Thursday's limit has none, and a 3-day stretch's
                // window is easy-only.
                runCaps = mapOf(limitedFirst.toString() to cap),
                runDays = schedule(spec).runDays.map { it.name },
                longRunDay = "SUNDAY",
                levels =
                    WeekLevelsRecord(
                        spec.currentVolume,
                        ProgressionRule.levels(spec.currentVolume, null, spec.runsPerWeek, step, spec.fullWeeks),
                    ),
                revisedFrom = REPLACED_ID,
                buildPeakWeek = spec.basis.peakWeek ?: 0.0,
                // The day the request was made (user feedback 2026-12-05).
                builtOn = "${PlanFixtures.TODAY}",
                // Sized in running distance, walks counting none (COR-1).
                walksCounted = false,
                fitnessAnchor =
                    spec.anchor?.let {
                        FitnessAnchorRecord(
                            it.source.name,
                            it.date.toString(),
                            it.distanceM,
                            it.timeSec,
                            spec.anchorVdot,
                            it.activityId,
                        )
                    },
            ),
            record,
        )
        assertEquals(plan.intent, DtoMapping.planIntent(record), "lossless")
        val realigned = plan.intent.copy(realignedLayoff = DateStretch(awayFirst, awayFirst.plusDays(2)))
        val realignedRecord = record(plan.copy(intent = realigned))
        assertEquals(DateRangeRecord(awayFirst.toString(), awayFirst.plusDays(2).toString()), realignedRecord.realignedLayoff)
        assertEquals(realigned, DtoMapping.planIntent(realignedRecord))
    }

    @Test
    fun `a record from before intents reads as a Race plan with nothing recorded and analyses as it did (AC 187)`() {
        val legacy =
            PlanRecord(
                FOLDER_ID,
                OWNER,
                ATHLETE,
                "DANIELS",
                raceDate = "2027-05-29",
                requestedStartDate = start.toString(),
                runsPerWeek = 5,
            )
        val plan = edited(PlanFixtures.generate(athleteRequest(DanielsMethod()).copy(downWeekEvery = 3)))

        assertEquals(PlanIntent.NONE, DtoMapping.planIntent(legacy))
        val suggestions = PlanFixtures.analyse(plan, DtoMapping.planIntent(legacy))
        assertTrue(suggestions.isNotEmpty())
        assertEquals(PlanFixtures.analyse(plan, PlanIntent.NONE), suggestions)
    }

    @Test
    fun `a race record from before taper weeks were stored judges its plan by the peak 3 weeks out every plan then had`() {
        // A Daniels marathon still tapers as every race plan did then: the peak 3 weeks before race week.
        val method = DanielsMethod()
        val request =
            PlanFixtures.request(
                method,
                raceDistanceM = MARATHON_M,
                ceiling = PlanFixtures.athleteVolume(method),
                currentVolume = PlanFixtures.athleteVolume(method),
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val plan = PlanFixtures.generate(request)
        val legacy = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE).copy(taperWeeks = null)
        val rule5 = { record: PlanRecord -> PlanFixtures.analyse(plan, DtoMapping.planIntent(record)).filter { it.ruleId == Rule.R5.id } }

        assertEquals(2, plan.intent.taperWeeks)
        assertEquals(3, DtoMapping.planIntent(legacy).peakWeeksBeforeRace)
        assertEquals(emptyList(), rule5(legacy))
        assertEquals(1, rule5(legacy.copy(taperWeeks = 1)).size, "judged by a 10K's taper, the plan peaks a week early")
    }

    @Test
    fun `a record d095f33 wrote keeps its away and limited stretches, levels and layoff in the intent read back (AC 186)`(
        @TempDir dir: Path,
    ) {
        val file = dir.resolve("preferences.json")
        file.writeText(
            """
            {"plans": {"700": {"folderId": 700, "ownerId": "$OWNER", "athleteId": "$ATHLETE", "method": "DANIELS",
              "raceDate": "2027-06-05", "raceDistanceMeters": 42195.0, "requestedStartDate": "2027-03-08", "runsPerWeek": 5,
              "origin": "GENERATED", "planType": "RACE", "downWeekEvery": 4, "downWeekIndexes": [3],
              "awayStretches": [{"first": "2027-03-20", "last": "2027-03-26", "availability": "UNAVAILABLE"},
                                {"first": "2027-04-02", "last": "2027-04-03", "availability": "LIMITED", "capSec": $LIMITED_CAP_SEC},
                                {"first": "2027-04-04", "last": "2027-04-04", "availability": "LIMITED"}],
              "limitedWeekdays": {"THURSDAY": null}, "runDays": ["MONDAY", "WEDNESDAY", "SUNDAY"], "longRunDay": "SUNDAY",
              "weekLevels": [80000.0, 82000.0], "levelBeforeWeek1": 78000.0,
              "realignedLayoffFirst": "2027-03-20", "realignedLayoffLast": "2027-03-26"}}}
            """.trimIndent(),
        )

        val intent = DtoMapping.planIntent(PreferencesStore(file).load().plans.getValue("700"))

        val date = { text: String -> LocalDate.parse(text) }
        assertEquals(
            PlanIntent(
                planType = PlanType.RACE,
                // Not stored: the race week a Daniels marathon plans.
                raceWeek = RaceWeekShape.EASY,
                downWeekIndexes = setOf(3),
                awayStretches = listOf(DateStretch(date("2027-03-20"), date("2027-03-26"))),
                limitedStretches = listOf(DateStretch(date("2027-04-02"), date("2027-04-04"))),
                cappedStretches = listOf(DateStretch(date("2027-04-02"), date("2027-04-03"))),
                limitedWeekdays = mapOf(kotlinx.datetime.DayOfWeek.THURSDAY to null),
                levels = WeekLevels(78_000.0, listOf(80_000.0, 82_000.0)),
                realignedLayoff = DateStretch(date("2027-03-20"), date("2027-03-26")),
            ),
            intent,
        )
    }

    @Test
    fun `the Checks card and the written plan's analysis from its record agree with down weeks, away and limited days (AC 184)`() {
        for (method in listOf(DanielsMethod(), SinglesMethod())) {
            val awayFirst = start.plusWeeks(5).plusDays(4)
            val limitedFirst = start.plusWeeks(8).plusDays(1)
            val availability =
                PlanAvailability(
                    PlanFixtures.away(awayFirst..awayFirst.plusDays(6)).days +
                        PlanFixtures
                            .away(
                                limitedFirst..limitedFirst.plusDays(1),
                                availability = Availability.LIMITED,
                                capSec = LIMITED_CAP_SEC,
                            ).days,
                )
            val built =
                PlanFixtures.generate(
                    athleteRequest(method).copy(downWeekEvery = if (method.id == MethodId.DANIELS) 3 else 4, availability = availability),
                )
            // The edit in week 8, which its limited days hold, is left unjudged only through the recorded intent.
            for (plan in listOf(built, edited(built), edited(built, raisedWeek = 8))) {
                val written = writtenChecks(plan, DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE))
                val preview =
                    RulesEngine
                        .planChecks(
                            plan,
                            PlanFixtures.TODAY.toKotlinLocalDate(),
                        ).associate { it.rule to it.finding?.reason }

                assertEquals(preview, written, "${method.id}")
            }
            assertTrue(
                RulesEngine.planChecks(edited(built), PlanFixtures.TODAY.toKotlinLocalDate()).any { it.finding != null },
                "${method.id} the edit is judged",
            )
        }
    }

    /** Each plan-shape rule's first finding on [plan] written and analysed from its [record], as the analysis reads it. */
    private fun writtenChecks(
        plan: GeneratedPlan,
        record: PlanRecord,
    ): Map<Rule, String?> {
        val method = plan.spec.method
        val raceDate = record.raceDate?.let(LocalDate::parse)
        val basis = DtoMapping.progressionBasis(checkNotNull(record.basis))
        val input =
            AnalysisInput(
                today = PlanFixtures.TODAY.toKotlinLocalDate(),
                plan =
                    WorkoutClassifier.classify(
                        plan.previewFolder,
                        plan.written(),
                        method,
                        raceDate?.toKotlinLocalDate(),
                        requestedStartDate = record.requestedStartDate?.let(kotlinx.datetime.LocalDate::parse),
                    ),
                methodKnown = true,
                runsPerWeek = checkNotNull(record.runsPerWeek),
                volumeCeiling = record.peakCeiling,
                activities = emptyList(),
                activitiesFrom = PlanFixtures.TODAY.toKotlinLocalDate(),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = raceDate?.toKotlinLocalDate(),
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                athleteBasis = basis,
                planBasis = basis,
                planIntent = DtoMapping.planIntent(record),
            )
        val byRule = RulesEngine.analyse(input).groupBy { it.ruleId }
        return Rule.entries
            .filter {
                it.checkName != null &&
                    it.appliesTo(
                        method.id,
                    )
            }.associateWith { byRule[it.id]?.firstOrNull()?.reason }
    }

    /** [plan] hand-edited so rule 1 has something to say: its week 2 long run doubled, an easy run added in [raisedWeek]. */
    private fun edited(
        plan: GeneratedPlan,
        raisedWeek: Int = 3,
    ): GeneratedPlan {
        val long = plan.workouts.first { it.weekIndex == 2 && it.kind == WorkoutKind.LONG }
        val free =
            DayOfWeek.entries.map { start.plusWeeks(raisedWeek.toLong()).with(it) }.first { date ->
                plan.workouts.none {
                    it.date ==
                        date.toKotlinLocalDate()
                }
            }
        val extra = if (plan.spec.method.volumeUnit == DanielsMethod().volumeUnit) 3 * METERS_PER_MILE else EXTRA_SEC
        return PlanFixtures.withRun(PlanFixtures.withRun(plan, long.date.toJavaLocalDate(), 2 * long.volume), free, extra)
    }

    private fun athleteRequest(method: TrainingMethod): PlanRequest =
        PlanFixtures.request(
            method,
            weeks = 12,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
        )

    private fun record(plan: GeneratedPlan): PlanRecord = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)

    private companion object {
        const val FOLDER_ID = 900L
        const val REPLACED_ID = 700L
        const val OWNER = "i900001"
        const val ATHLETE = "i900002"
        const val LIMITED_CAP_SEC = 2700
        const val EXTRA_SEC = 1800.0
    }

    @Test
    fun `move AC 110 stored deviations map to the domain's, and one whose dates do not parse is left out`() {
        val record =
            PlanRecord(
                folderId = 720,
                ownerId = "i900001",
                athleteId = "i900002",
                method = "DANIELS",
                acceptedDeviations =
                    listOf(
                        AcceptedDeviationRecord(3001, "2026-12-09", "Limited day", reason = "Kept short"),
                        AcceptedDeviationRecord(3002, "2026-12-10", "Long run within its share of each week", "2026-12-07", "Short week"),
                        AcceptedDeviationRecord(3003, "9 Dec", "Limited day", reason = "Bad date"),
                        AcceptedDeviationRecord(3004, "2026-12-10", "Limited day", "Monday", "Bad week"),
                    ),
            )

        val deviations = DtoMapping.acceptedDeviations(record)

        assertEquals(
            listOf(
                AcceptedDeviation(3001, LocalDate.of(2026, 12, 9), "Limited day", null, "Kept short"),
                AcceptedDeviation(
                    3002,
                    LocalDate.of(2026, 12, 10),
                    "Long run within its share of each week",
                    LocalDate.of(2026, 12, 7),
                    "Short week",
                ),
            ),
            deviations,
        )
        assertEquals(record.acceptedDeviations.take(2), deviations.map(DtoMapping::acceptedDeviationRecord))
    }
}
