package com.runningcoach.domain

import com.runningcoach.testing.DownWeekChecks
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.spec
import kotlinx.datetime.toJavaLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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

        assertEquals(DayOfWeek.MONDAY, spec.startDate.toJavaLocalDate().dayOfWeek)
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
            listOf(ValidationError(PlanRequestValidator.FIELD_DOWN_WEEKS, "Choose down weeks every 4th, 5th or 6th week, or Off.")),
            errors,
        )
    }

    @Test
    fun `each interval N is named by its down week's place in the cycle, N build weeks then the down week`() {
        assertEquals(
            listOf("4th", "5th", "6th"),
            PlanRequestValidator.DOWN_WEEK_INTERVALS.sorted().map(PlanRequestValidator::downWeekOrdinal),
        )
        assertEquals(
            listOf("2nd", "3rd", "11th", "12th", "13th", "21st"),
            listOf(1, 2, 10, 11, 12, 20).map(PlanRequestValidator::downWeekOrdinal),
        )
    }

    @Test
    fun `both methods default to Off in the domain and builder (AC 87)`() {
        for (method in listOf(DanielsMethod(), SinglesMethod())) {
            val request = PlanFixtures.request(method, weeks = 18, currentVolume = PlanFixtures.athleteVolume(method))
            val spec = spec(request)

            assertNull(request.downWeekEvery, "${method.id} request")
            assertNull(spec.downWeekEvery, "${method.id} spec")
            assertTrue(PlanGenerator.generate(spec).weeks.none { it.downWeek }, "${method.id} plan")
            assertNull(method.defaultDownWeekEvery, "${method.id} builder default")
        }
        assertEquals(PlanRequestValidator.DOWN_WEEK_INTERVALS, setOf(3, 4, 5))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a plan of 8 weeks or fewer has no down week from any start weekday (AC 90)`(method: TrainingMethod) {
        for (weeks in 6..8) {
            PlanFixtures.forEachStartWeekday(spec(request(method, weeks, every = 3))) { spec ->
                assertEquals(emptyList(), DownWeeks.candidates(spec), "$weeks weeks from ${spec.startDate.toJavaLocalDate().dayOfWeek}")
                assertTrue(
                    PlanGenerator.generate(spec).weeks.none { it.downWeek },
                    "$weeks weeks from ${spec.startDate.toJavaLocalDate().dayOfWeek}",
                )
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

    @ParameterizedTest(name = "{0} ceiling ×{1}")
    @MethodSource("isolationCases")
    fun `every week but the down weeks equals the Off plan's, whether the ceiling or the guard sets the ramp (AC 95, 100)`(
        method: TrainingMethod,
        ceilingFactor: Double,
    ) {
        PlanFixtures.forEachStartWeekday(spec(request(method, 18, every = 3, ceilingFactor = ceilingFactor))) { spec ->
            val (plan, off) = withOff(spec)
            val down = plan.weeks.filter { it.downWeek }.map { it.index }
            val same = { p: GeneratedPlan ->
                p.workouts.filter { it.weekIndex !in down }.map { listOf(it.day, it.name, it.description, it.volume) }
            }

            assertTrue(down.isNotEmpty(), "${spec.startDate.toJavaLocalDate().dayOfWeek}")
            assertEquals(same(off), same(plan), "${spec.startDate.toJavaLocalDate().dayOfWeek}")
            assertEquals(off.weeks.map { it.phase }, plan.weeks.map { it.phase }, "${spec.startDate.toJavaLocalDate().dayOfWeek}")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a guard-bound ramp guards the weeks after a down week by the week it replaced, with no rule 1 flag (AC 95, 99, 178)`(
        method: TrainingMethod,
    ) {
        // A Daniels ramp held under 40 mi a week (30 mi, a 6 mi longest run): above it Daniels' Upper band caps every run
        // at 150 minutes, under the per-run guard, which then never binds ([DanielsBands]).
        val request =
            if (method.id == MethodId.DANIELS) {
                PlanFixtures.request(
                    method,
                    weeks = 30,
                    currentVolume = 30 * METERS_PER_MILE,
                    recentLongestRun = 6 * METERS_PER_MILE,
                    ceiling = 39 * METERS_PER_MILE,
                    downWeekEvery = 4,
                )
            } else {
                request(method, 30, every = 4)
            }
        PlanFixtures.forEachStartWeekday(spec(request)) { spec ->
            val (plan, off) = withOff(spec)
            val unit = method.volumeUnit
            val intended = PlanFixtures.perRunGuards(plan, off)
            // The guard measured on the down weeks' own runs, lower than the intended one once a replaced week set it.
            val asBuilt = PlanFixtures.perRunGuards(plan, plan)
            val longest = { index: Int -> plan.workouts.filter { it.weekIndex == index }.maxOf { PlanFixtures.stepVolume(it, unit) } }
            val after = plan.weeks.filter { it.downWeek }.map { it.index + 1 }

            // The premise: the guard binds, so a week after a down week runs past the as-built guard, within the intended one.
            assertTrue(
                after.any { longest(it) > asBuilt[it] + 1e-6 },
                "${spec.startDate.toJavaLocalDate().dayOfWeek}: no week after a down week binds",
            )
            after.forEach { assertTrue(longest(it) <= intended[it] + 1e-6, "${spec.startDate.toJavaLocalDate().dayOfWeek} week $it") }
            DownWeekChecks.assertDownWeeks(plan, off)
            PlanFixtures.assertIntentHolds(plan)
        }
    }

    @Test
    fun `a down week is sized from the final week before it, and a week before too small for one leaves none (AC 97, COR-4)`() {
        // Daniels: 0.1 mi units, a 1 mi minimum. 0.8 of 2.6 mi holds a long run and an easy run at a mile; 2.4 mi does not.
        val unit = ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
        val mile = METERS_PER_MILE
        val size = assertNotNull(DownWeeks.size(2.6 * mile, 1.3 * mile, unit, minimumUnits = 10))

        assertEquals(0.8 * 2.6 * mile, size.target, 1e-6)
        assertEquals(10, size.longCapUnits)
        assertNull(DownWeeks.size(2.4 * mile, 1.3 * mile, unit, minimumUnits = 10), "0.8 of the week is under two minima")
        assertNull(DownWeeks.size(2.6 * mile, 1.2 * mile, unit, minimumUnits = 10), "0.8 of the long run is under a minimum")
        assertNull(DownWeeks.size(2.6 * mile, null, unit, minimumUnits = 10), "a week with no long run")
        // Placement reads each candidate's week before through the one function given, and places none it cannot size.
        val spec = spec(request(DanielsMethod(), 18, every = 3))
        val asked = mutableListOf<Int>()
        val placed = DownWeeks.placed(spec, held = emptySet()) { previous -> asked.add(previous).let { size.takeIf { previous != 7 } } }

        assertEquals(listOf(3, 7, 11), asked)
        assertEquals(listOf(4, 12), placed.keys.toList())
    }

    @Test
    fun `a week too small to hold a long run and an easy run at a mile each stays as in the Off plan (AC 97)`() {
        // 2 mi a week over 5 runs holds 2 mi through full week 3: 0.8 of week 3 is under 2 mi. Each rise is at most 30%
        // (user decision 2026-12-14), so week 7's 3.3 mi is still too small for week 8; week 12 has grown.
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 2, weeks = 18, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val (plan, off) = withOff(spec(request.copy(downWeekEvery = 3)))
        val week4 = plan.spec.weekIndex(4)
        val workouts = { p: GeneratedPlan -> p.workouts.filter { it.weekIndex == week4 } }

        assertTrue(0.8 * plan.weekVolume(week4 - 1) < 2 * METERS_PER_MILE, "${plan.weekVolume(week4 - 1)}")
        assertEquals(listOf(12), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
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
        fun isolationCases(): List<Arguments> =
            PlanFixtures.methods().flatMap { method -> listOf(1.0, PlanFixtures.GENEROUS_CEILING).map { Arguments.of(method, it) } }

        @JvmStatic
        fun placements(): List<Arguments> =
            listOf(
                // 10K plans: Daniels peaks 2 weeks before race week, Singles the week before.
                Arguments.of(MethodId.DANIELS, 3, 18, listOf(4, 8, 12)),
                Arguments.of(MethodId.SINGLES, 4, 18, listOf(5, 10, 15)),
                Arguments.of(MethodId.DANIELS, 3, 12, listOf(4, 8)),
                Arguments.of(MethodId.DANIELS, 5, 18, listOf(6, 12)),
                Arguments.of(MethodId.DANIELS, 3, 9, listOf(4)),
            )
    }
}
