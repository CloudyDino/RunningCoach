package com.runningcoach.app

import com.runningcoach.data.AwayStretchRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.Availability
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanAvailability
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.Rule
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.schedule
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A generated plan's record and the intent read back from it (SPEC AC 131, 184–187). */
class PlanRecordMappingTest {
    private val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY)

    @Test
    fun `Base, Maintenance and Post-race records store their type and no race, a Post-race record its race in its own fields (AC 131)`() {
        val method = DanielsMethod()
        val base = record(plan(athleteRequest(method).copy(planType = PlanType.BASE, raceDate = null, baseWeeks = 10)))
        val maintenance = record(plan(athleteRequest(method).copy(planType = PlanType.MAINTENANCE, raceDate = null)))
        val raceDay = start.minusDays(1)
        val postRace = record(plan(PlanFixtures.postRaceRequest(method, HALF_MARATHON_M)))

        assertEquals(listOf("BASE", "MAINTENANCE", "POST_RACE"), listOf(base, maintenance, postRace).map { it.planType })
        for (record in listOf(base, maintenance, postRace)) {
            assertNull(record.raceDate, record.planType)
            assertNull(record.raceDistanceMeters, record.planType)
        }
        listOf(base, maintenance).forEach {
            assertEquals(listOf(null, null, null), listOf(it.postRaceDate, it.postRaceDistanceMeters, it.postRaceVolume))
        }
        assertEquals(raceDay.toString(), postRace.postRaceDate)
        assertEquals(HALF_MARATHON_M, postRace.postRaceDistanceMeters)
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
                downWeekEvery = method.defaultDownWeekEvery,
                availability = availability,
                limitedWeekdays = mapOf(DayOfWeek.THURSDAY to null),
            )
        val plan = plan(request)
        val spec = plan.spec
        val off = PlanGenerator.generate(spec.copy(downWeekEvery = null))
        val downWeeks = plan.weeks.filter { it.downWeek }.map { it.index }
        val step = ProgressionRule.perSessionStep(method.volumeUnit, plan.bands.e.fastSecPerMi)

        val record = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE, revisedFrom = REPLACED_ID)

        assertTrue(downWeeks.isNotEmpty(), "the plan has down weeks")
        assertEquals(
            PlanRecord(
                folderId = FOLDER_ID,
                ownerId = OWNER,
                athleteId = ATHLETE,
                method = "DANIELS",
                raceDate = spec.raceDate.toString(),
                raceDistanceMeters = spec.raceDistanceM,
                requestedStartDate = spec.startDate.toString(),
                runsPerWeek = spec.runsPerWeek,
                peakCeiling = spec.volumeCeiling,
                basis = ProgressionBasisRecord(spec.currentVolume, recentLongestRun = spec.recentLongestRun),
                planType = "RACE",
                downWeekEvery = method.defaultDownWeekEvery,
                downWeekIndexes = downWeeks,
                replacedLongestRuns = downWeeks.associateWith { i -> off.workouts.filter { it.weekIndex == i }.maxOf { it.volume } },
                awayStretches =
                    listOf(
                        AwayStretchRecord(awayFirst.toString(), awayFirst.plusDays(2).toString(), "UNAVAILABLE"),
                        AwayStretchRecord(limitedFirst.toString(), limitedFirst.toString(), "LIMITED", LIMITED_CAP_SEC),
                        AwayStretchRecord(limitedFirst.plusDays(1).toString(), limitedFirst.plusDays(1).toString(), "LIMITED"),
                    ),
                limitedWeekdays = mapOf("THURSDAY" to null),
                runDays = schedule(spec).runDays.map { it.name },
                longRunDay = "SUNDAY",
                weekLevels = ProgressionRule.levels(spec.currentVolume, null, spec.runsPerWeek, step, spec.fullWeeks),
                levelBeforeWeek1 = spec.currentVolume,
                revisedFrom = REPLACED_ID,
            ),
            record,
        )
        assertEquals(plan.intent, DtoMapping.planIntent(record), "lossless")
        val realigned = plan.intent.copy(realignedLayoff = DateStretch(awayFirst, awayFirst.plusDays(2)))
        val realignedRecord = record(plan.copy(intent = realigned))
        assertEquals(
            listOf(awayFirst.toString(), awayFirst.plusDays(2).toString()),
            listOf(realignedRecord.realignedLayoffFirst, realignedRecord.realignedLayoffLast),
        )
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
        val plan = edited(plan(athleteRequest(DanielsMethod()).copy(downWeekEvery = 3)))

        assertEquals(PlanIntent.NONE, DtoMapping.planIntent(legacy))
        val suggestions = PlanFixtures.analyse(plan, DtoMapping.planIntent(legacy))
        assertTrue(suggestions.isNotEmpty())
        assertEquals(PlanFixtures.analyse(plan, null), suggestions)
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
            val built = plan(athleteRequest(method).copy(downWeekEvery = method.defaultDownWeekEvery, availability = availability))
            // The edit in week 8, which its limited days hold, is left unjudged only through the recorded intent.
            for (plan in listOf(built, edited(built), edited(built, raisedWeek = 8))) {
                val written = writtenChecks(plan, DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE))
                val preview = RulesEngine.planChecks(plan, PlanFixtures.TODAY).associate { it.rule to it.finding?.reason }

                assertEquals(preview, written, "${method.id}")
            }
            assertTrue(
                RulesEngine.planChecks(edited(built), PlanFixtures.TODAY).any { it.finding != null },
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
                today = PlanFixtures.TODAY,
                plan =
                    WorkoutClassifier.classify(
                        plan.previewFolder,
                        plan.written(),
                        method,
                        raceDate,
                        requestedStartDate = record.requestedStartDate?.let(LocalDate::parse),
                    ),
                methodKnown = true,
                runsPerWeek = checkNotNull(record.runsPerWeek),
                volumeCeiling = record.peakCeiling,
                activities = emptyList(),
                activitiesFrom = PlanFixtures.TODAY,
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = raceDate,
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
                        date
                }
            }
        val extra = if (plan.spec.method.volumeUnit == DanielsMethod().volumeUnit) 3 * METERS_PER_MILE else EXTRA_SEC
        return PlanFixtures.withRun(PlanFixtures.withRun(plan, long.date, 2 * long.volume), free, extra)
    }

    private fun athleteRequest(method: TrainingMethod): PlanRequest =
        PlanFixtures.request(
            method,
            weeks = 12,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
        )

    private fun plan(request: PlanRequest): GeneratedPlan =
        PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)

    private fun record(plan: GeneratedPlan): PlanRecord = DtoMapping.planRecord(plan, FOLDER_ID, OWNER, ATHLETE)

    private companion object {
        const val FOLDER_ID = 900L
        const val REPLACED_ID = 700L
        const val OWNER = "i900001"
        const val ATHLETE = "i900002"
        const val LIMITED_CAP_SEC = 2700
        const val EXTRA_SEC = 1800.0
    }
}
