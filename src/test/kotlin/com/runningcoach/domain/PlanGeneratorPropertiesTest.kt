package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Plan-shape properties over a grid of methods, run counts, lengths, unavailable days, races and ceilings. */
class PlanGeneratorPropertiesTest {
    data class Case(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val unavailableDays: Set<DayOfWeek>,
        val raceDistanceM: Double,
        val ceilingFactor: Double,
    ) {
        override fun toString() =
            "${method.id} runs=$runsPerWeek weeks=$weeks off=$unavailableDays race=$raceDistanceM ceiling×$ceilingFactor"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("grid")
    fun `every generated plan keeps the plan-shape properties`(case: Case) {
        val request =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                unavailableDays = case.unavailableDays,
                longRunDay = LONG_RUN_DAY,
                raceDistanceM = case.raceDistanceM,
                raceDay = RACE_DAY,
            )
        val plan = PlanFixtures.plan(request, case.ceilingFactor)
        val spec = plan.spec
        val method = spec.method
        val bands = plan.bands
        val raceWeek = spec.weeks - 1
        val nonRace = plan.workouts.filter { it.kind != WorkoutKind.RACE }

        assertEquals(DayOfWeek.MONDAY, spec.startDate.dayOfWeek, "AC 55 start")
        plan.workouts.forEach { assertEquals(ChronoUnit.DAYS.between(spec.startDate, it.date).toInt(), it.day, "day offset of $it") }
        assertEquals(plan.workouts.sortedBy { it.day }, plan.workouts, "workouts in day order")

        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        assertEquals(request.raceDate, race.date, "AC 56 race date")
        assertEquals(raceWeek, race.weekIndex, "race in the week after the last training week")

        nonRace.forEach { assertTrue(it.date.dayOfWeek !in case.unavailableDays, "AC 57 ${it.date.dayOfWeek} unavailable: $it") }

        for (week in 0 until raceWeek) {
            val workouts = plan.workouts.filter { it.weekIndex == week }
            assertEquals(case.runsPerWeek, workouts.size, "AC 58 runs in week $week")
            assertEquals(1, workouts.count { it.kind == WorkoutKind.LONG }, "one long run in week $week")
        }
        plan.workouts.filter { it.kind == WorkoutKind.LONG }.forEach { assertEquals(LONG_RUN_DAY, it.date.dayOfWeek, "AC 59 $it") }

        for (week in 0..raceWeek) {
            assertTrue(plan.weekVolume(week) <= spec.volumeCeiling, "AC 60 week $week ${plan.weekVolume(week)} > ${spec.volumeCeiling}")
        }

        val longShareWeeks =
            (0..raceWeek).filter { week ->
                plan.workouts.any {
                    it.weekIndex == week &&
                        it.kind == WorkoutKind.LONG &&
                        it.volume > method.longRunMaxShare * plan.weekVolume(week)
                }
            }
        assertTrue(longShareWeeks.size <= method.longRunExceptionAllowance, "AC 61 long-run share exceeded in $longShareWeeks")
        assertTrue(longShareWeeks.zipWithNext().none { (a, b) -> b == a + 1 }, "AC 61 consecutive exceptions $longShareWeeks")

        for (workout in nonRace) {
            val thresholdSec = PlanFixtures.zoneVolume(workout, method.thresholdZone, bands, VolumeUnit.TIME_SEC)
            assertTrue(thresholdSec <= method.thresholdMaxSecPerSession, "AC 65 $thresholdSec s of ${method.thresholdZone} in $workout")
        }

        assertEquals(method.bands(Vdot.vdot(FIVE_K_M, 1500.0)), bands, "AC 155 bands from the anchor")
        val leaves = plan.workouts.flatMap(PlanFixtures::leaves)
        leaves.forEach { assertTrue(it.pace in bands.all(), "AC 75 off-method pace on $it") }

        leaves.forEach { leaf ->
            assertEquals(leaf.intensity == StepIntensity.REST, leaf.pace == bands.rest, "AC 141 rest band iff rest intensity: $leaf")
            if (leaf.intensity == StepIntensity.REST) {
                assertTrue(leaf.hasLabel(StepLabels.JOG) || leaf.hasLabel(StepLabels.WALK_BACK), "AC 141 recovery label: $leaf")
            }
        }

        for (workout in plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }) {
            val run = workout.steps.first() as LeafStep
            assertTrue(run.volume(method.volumeUnit) >= method.easyRunMinimum - 1e-9, "easy-run minimum: $workout")
        }
    }

    @Test
    fun `the plan's VDOT is the normalised anchor's, so a 4900 m effort reads as its 5000 m equivalent (AC 155)`() {
        val anchor = PlanFixtures.FIVE_K_ANCHOR.copy(distanceM = 4900.0, timeSec = 1470.0)
        for (method in listOf(DanielsMethod(), SinglesMethod())) {
            val request = PlanFixtures.request(method, anchor = anchor)

            val plan = PlanFixtures.plan(request, 1.2)

            assertEquals(Vdot.vdot(FIVE_K_M, 1500.0), plan.spec.anchorVdot, 1e-9)
            assertEquals(method.bands(plan.spec.anchorVdot), plan.bands)
        }
        val zones = Vdot.zones(Vdot.vdot(FIVE_K_M, 1500.0))
        val daniels = PlanFixtures.plan(PlanFixtures.request(DanielsMethod(), anchor = anchor), 1.2).bands
        assertEquals(listOf(zones.e, zones.m, zones.t, zones.i, zones.r), listOf(daniels.e, daniels.m, daniels.t, daniels.i, daniels.r))
    }

    @Test
    fun `generate refuses a spec whose shape or ceiling the validator would reject`() {
        val request = PlanFixtures.request(DanielsMethod())
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(startDate = spec.startDate.plusDays(1))) }
        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(weeks = spec.weeks + 1)) }
        assertThrows<IllegalArgumentException> {
            PlanGenerator.generate(
                spec.copy(volumeCeiling = PlanGenerator.minimumCeiling(spec) * 0.9),
            )
        }
    }

    companion object {
        private val LONG_RUN_DAY = DayOfWeek.SUNDAY

        // Saturday is also unavailable in the second day set, so the race lands on an unavailable weekday (AC 57).
        private val RACE_DAY = DayOfWeek.SATURDAY

        @JvmStatic
        fun grid(): List<Case> =
            listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                listOf(emptySet(), setOf(DayOfWeek.WEDNESDAY, RACE_DAY)).flatMap { off ->
                    (3..7).filter { it <= DayOfWeek.entries.size - off.size }.flatMap { runs ->
                        listOf(6, 7, 12, 18, 30).flatMap { weeks ->
                            listOf(TEN_K_M, MARATHON_M).flatMap { race ->
                                listOf(1.0, 1.5).map { factor -> Case(method, runs, weeks, off, race, factor) }
                            }
                        }
                    }
                }
            }
    }
}
