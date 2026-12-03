package com.runningcoach.domain

import com.runningcoach.testing.DownWeekChecks
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Down weeks in the generator (SPEC AC 86–100), on the marathon-capable fixture athlete unless a case says otherwise. */
class DownWeeksTest {
    private fun request(
        method: TrainingMethod,
        weeks: Int,
        every: Int?,
        ceilingFactor: Double = PlanFixtures.GENEROUS_CEILING,
    ): PlanRequest =
        PlanFixtures.request(
            method,
            weeks = weeks,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
            ceiling = minOf(ceilingFactor * PlanFixtures.athleteVolume(method), PlanFixtures.GENEROUS_CEILING),
            downWeekEvery = every,
        )

    private fun spec(request: PlanRequest): PlanSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

    private fun withOff(spec: PlanSpec): Pair<GeneratedPlan, GeneratedPlan> =
        PlanGenerator.generate(spec) to PlanGenerator.generate(spec.copy(downWeekEvery = null))

    @ParameterizedTest(name = "{0} every {1}, {2} weeks: {3}")
    @MethodSource("placements")
    fun `down weeks fall on full weeks m(N + 1) through B - 2 (AC 88)`(
        id: MethodId,
        every: Int,
        weeks: Int,
        expected: List<Int>,
    ) {
        val spec = spec(request(methodFor(id), weeks, every))
        val (plan, off) = withOff(spec)

        assertEquals(DayOfWeek.MONDAY, spec.startDate.dayOfWeek)
        assertEquals(expected, DownWeeks.candidates(spec))
        assertEquals(expected, plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        DownWeekChecks.assertDownWeeks(plan, off)
    }

    @ParameterizedTest(name = "every {0}")
    @ValueSource(ints = [0, 1, 2, 6, 7])
    fun `a down-week interval other than 3, 4, 5 or Off is a field error before any plan is built (AC 86)`(every: Int) {
        // A ceiling no plan fits would add a ceiling error once a plan were built; the interval error stands alone.
        val request = request(DanielsMethod(), 18, every).copy(volumeCeiling = 1.0)

        val errors = assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(request)).errors

        assertEquals(
            listOf(ValidationError(PlanRequestValidator.FIELD_DOWN_WEEKS, "Choose down weeks every 3, 4 or 5 weeks, or Off.")),
            errors,
        )
    }

    @Test
    fun `the domain default is Off, and each method names its builder default (AC 87)`() {
        val request = PlanFixtures.request(DanielsMethod(), weeks = 18, currentVolume = PlanFixtures.athleteVolume(DanielsMethod()))
        val spec = spec(request)

        assertNull(request.downWeekEvery)
        assertNull(spec.downWeekEvery)
        assertTrue(PlanGenerator.generate(spec).weeks.none { it.downWeek })
        assertEquals(3, DanielsMethod().defaultDownWeekEvery)
        assertEquals(4, SinglesMethod().defaultDownWeekEvery)
        assertEquals(PlanRequestValidator.DOWN_WEEK_INTERVALS, setOf(3, 4, 5))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a plan of 8 weeks or fewer has no down week from any start weekday (AC 90)`(method: TrainingMethod) {
        for (weeks in 6..8) {
            PlanFixtures.forEachStartWeekday(spec(request(method, weeks, every = 3))) { spec ->
                assertEquals(emptyList(), DownWeeks.candidates(spec), "$weeks weeks from ${spec.startDate.dayOfWeek}")
                assertTrue(PlanGenerator.generate(spec).weeks.none { it.downWeek }, "$weeks weeks from ${spec.startDate.dayOfWeek}")
            }
        }
    }

    @Test
    fun `a Daniels down week is easy running at 0_8 of the week before, its hard session dropped (AC 91, 93, 94)`() {
        val (plan, off) = withOff(spec(request(DanielsMethod(), 18, every = 3, ceilingFactor = 1.0)))
        val unit = VolumeUnit.DISTANCE_M
        // Full week 8 is an R week; weeks 1-4 are base weeks with no session.
        val week8 = plan.spec.weekIndex(8)
        val down = plan.workouts.filter { it.weekIndex == week8 }
        val before = off.workouts.filter { it.weekIndex == week8 - 1 }

        assertTrue(off.workouts.any { it.weekIndex == week8 && it.kind == WorkoutKind.QUALITY }, "the Off week has a session")
        assertEquals(setOf(WorkoutKind.EASY, WorkoutKind.LONG), down.map { it.kind }.toSet(), "$down")
        assertEquals(1, down.count { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }, "strides on one run")
        val beforeVolume = before.sumOf { PlanFixtures.stepVolume(it, unit) }
        assertTrue(down.sumOf { PlanFixtures.stepVolume(it, unit) } <= 0.8 * beforeVolume + 1e-6)
        val beforeLong = PlanFixtures.stepVolume(before.single { it.kind == WorkoutKind.LONG }, unit)
        assertTrue(down.maxOf { PlanFixtures.stepVolume(it, unit) } <= 0.8 * beforeLong + 1e-6)
    }

    @Test
    fun `a Singles down week holds no sub-T session and no strides (AC 93)`() {
        val (plan, off) = withOff(spec(request(SinglesMethod(), 18, every = 4, ceilingFactor = 1.0)))
        val week5 = plan.spec.weekIndex(5)
        val down = plan.workouts.filter { it.weekIndex == week5 }

        assertTrue(off.workouts.any { it.weekIndex == week5 && it.kind == WorkoutKind.QUALITY }, "the Off week has a session")
        assertTrue(down.all { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }, "$down")
        assertTrue(
            down.flatMap(PlanFixtures::leaves).none { it.pace in setOfNotNull(plan.bands.subT3, plan.bands.subT6, plan.bands.subT10) },
        )
        assertTrue(down.flatMap(PlanFixtures::leaves).none { it.hasLabel(StepLabels.STRIDES) })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `every week but the down weeks equals the Off plan's when the ceiling sets the ramp (AC 95, 100)`(method: TrainingMethod) {
        PlanFixtures.forEachStartWeekday(spec(request(method, 18, method.defaultDownWeekEvery, ceilingFactor = 1.0))) { spec ->
            val (plan, off) = withOff(spec)
            val down = plan.weeks.filter { it.downWeek }.map { it.index }
            val same = { p: GeneratedPlan ->
                p.workouts.filter { it.weekIndex !in down }.map { listOf(it.day, it.name, it.description, it.volume) }
            }

            assertTrue(down.isNotEmpty(), "${spec.startDate.dayOfWeek}")
            assertEquals(same(off), same(plan), "${spec.startDate.dayOfWeek}")
            assertEquals(off.weeks.map { it.phase }, plan.weeks.map { it.phase }, "${spec.startDate.dayOfWeek}")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a guard-bound ramp keeps every run after a down week within the per-run guard (AC 99)`(method: TrainingMethod) {
        PlanFixtures.forEachStartWeekday(spec(request(method, 30, every = 4))) { spec ->
            val (plan, off) = withOff(spec)
            DownWeekChecks.assertDownWeeks(plan, off)
        }
    }

    @Test
    fun `a week too small to hold a long run and an easy run at a mile each stays as in the Off plan (AC 97)`() {
        // 2 mi a week over 5 runs holds 2 mi through full week 4: 0.8 of week 3 is under 2 mi. Weeks 8 and 12 have grown.
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 2, weeks = 18, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val (plan, off) = withOff(spec(request.copy(downWeekEvery = 3)))
        val week4 = plan.spec.weekIndex(4)
        val workouts = { p: GeneratedPlan -> p.workouts.filter { it.weekIndex == week4 } }

        assertTrue(0.8 * plan.weekVolume(week4 - 1) < 2 * METERS_PER_MILE, "${plan.weekVolume(week4 - 1)}")
        assertEquals(listOf(8, 12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        assertEquals(workouts(off), workouts(plan))
        DownWeekChecks.assertDownWeeks(plan, off, lowerBound = false)
    }

    @Test
    fun `a low-volume down week drops runs, keeping its long run and an easy run at a mile or more (AC 98)`() {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 5, weeks = 18, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val (plan, off) = withOff(spec(request.copy(downWeekEvery = 3)))
        val week4 = plan.spec.weekIndex(4)
        val down = plan.workouts.filter { it.weekIndex == week4 }

        assertTrue(plan.weeks[week4].downWeek)
        assertTrue(down.size < off.workouts.count { it.weekIndex == week4 }, "$down")
        DownWeekChecks.assertDownWeeks(plan, off, lowerBound = false)
    }

    companion object {
        @JvmStatic
        fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())

        @JvmStatic
        fun placements(): List<Arguments> =
            listOf(
                Arguments.of(MethodId.DANIELS, 3, 18, listOf(4, 8, 12)),
                Arguments.of(MethodId.SINGLES, 4, 18, listOf(5, 10)),
                Arguments.of(MethodId.DANIELS, 3, 12, listOf(4)),
                Arguments.of(MethodId.DANIELS, 5, 18, listOf(6, 12)),
                Arguments.of(MethodId.DANIELS, 3, 9, listOf(4)),
            )
    }
}
