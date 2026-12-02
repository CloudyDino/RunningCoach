package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DanielsGeneratorTest {
    private val method = DanielsMethod()

    private fun plan(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) = PlanFixtures.plan(PlanFixtures.request(method, weeks = weeks, runsPerWeek = runs, raceDistanceM = raceDistanceM), ceilingFactor)

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `each session's T, I and R distance stays within its share of the week (AC 62, 63, 64)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)

        for (workout in plan.workouts.filter { it.kind != WorkoutKind.RACE }) {
            for ((zone, cap) in method.sessionZoneCaps) {
                val distance = PlanFixtures.zoneVolume(workout, zone, plan.bands, VolumeUnit.DISTANCE_M)
                val limit = cap * plan.weekVolume(workout.weekIndex)
                assertTrue(distance <= limit, "$zone $distance m > $limit m in $workout")
            }
        }
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `a week holds at most one T or I session and strides are not one (AC 66)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)

        for ((week, workouts) in plan.workouts.groupBy { it.weekIndex }) {
            val sessions =
                workouts.filter {
                    it.kind != WorkoutKind.RACE &&
                        qualityZones(it, plan.bands).any { zone -> zone == Zone.T || zone == Zone.I }
                }
            assertTrue(sessions.size <= 1, "week $week has ${sessions.size} T/I sessions")
            assertTrue(workouts.count { it.kind == WorkoutKind.QUALITY } <= 1, "week $week quality sessions")
        }
        val stridesRuns = plan.workouts.filter { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }
        assertTrue(stridesRuns.isNotEmpty())
        stridesRuns.forEach { assertEquals(WorkoutKind.EASY, it.kind, "strides run $it") }
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `R weeks precede I weeks, which precede T weeks (AC 67)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val weeksByZone = qualityWeeksByZone(plan)
        val r = weeksByZone[Zone.R].orEmpty()
        val i = weeksByZone[Zone.I].orEmpty()
        val t = weeksByZone[Zone.T].orEmpty()

        assertTrue(t.isNotEmpty(), "T weeks present")
        assertTrue(r.isEmpty() || i.isEmpty() || r.max() < i.min(), "R $r before I $i")
        assertTrue(i.isEmpty() || i.max() < t.min(), "I $i before T $t")
        assertTrue(r.isEmpty() || r.max() < t.min(), "R $r before T $t")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("shortGrid")
    fun `a plan too short for the full template has at least as many T weeks as I weeks (AC 68)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val weeksByZone = qualityWeeksByZone(plan)
        val t = weeksByZone[Zone.T].orEmpty().toSet()
        val i = weeksByZone[Zone.I].orEmpty().toSet()

        assertTrue(t.size >= i.size, "T weeks $t, I weeks $i")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `the week 3 weeks before race week peaks and later weeks strictly descend (AC 69)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val volumes = (0 until weeks).map(plan::weekVolume)
        val peak = weeks - 4

        volumes.forEachIndexed { week, v -> assertTrue(v <= volumes[peak], "week $week $v above peak ${volumes[peak]}") }
        for (week in peak + 1 until weeks) {
            assertTrue(volumes[week] < volumes[week - 1], "week $week ${volumes[week]} not below ${volumes[week - 1]}")
        }
    }

    @Test
    fun `a 9 mi athlete with a 3 mi longest run gets no week-1 run over 4 mi (AC 57)`() {
        val plan = PlanGenerator.generate(PlanFixtures.rampSpec(miles(9), miles(3), runs = 3, ceiling = miles(30), weeks = 12))

        plan.workouts.filter { it.weekIndex == 0 }.forEach {
            assertTrue(PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) <= miles(4) + 1e-6, "week-1 run $it")
        }
    }

    @Test
    fun `a 20 mi athlete with an 8 mi longest run starts at 19 to 21 mi (AC 58)`() {
        val plan = PlanGenerator.generate(PlanFixtures.rampSpec(miles(20), miles(8), runs = 3, ceiling = miles(50), weeks = 12))

        val week1 = PlanFixtures.weekStepVolume(plan, 0, VolumeUnit.DISTANCE_M)
        assertTrue(week1 in miles(19)..miles(21), "week 1 ${week1 / METERS_PER_MILE} mi")
    }

    @Test
    fun `a 20 mi athlete holds 4 weeks at each level and peaks at 26 mi in week 9 (AC 145)`() {
        val spec = PlanFixtures.rampSpec(miles(20), miles(8), runs = 3, ceiling = PlanFixtures.GENEROUS_CEILING, weeks = 12)
        val plan = PlanGenerator.generate(spec)
        val levels = List(4) { 20 } + List(4) { 23 } + 26

        levels.forEachIndexed { week, level ->
            assertEquals(miles(level), PlanFixtures.weekStepVolume(plan, week, VolumeUnit.DISTANCE_M), HALF_MILE, "full week ${week + 1}")
        }
        assertEquals(miles(26), PlanGenerator.safeRampPeak(spec), HALF_MILE)
        val phases = List(4) { PlanPhaseName.BASE } + List(4) { PlanPhaseName.BUILD } + PlanPhaseName.PEAK + List(3) { PlanPhaseName.TAPER }
        assertEquals(phases, plan.weeks.map { it.phase })
    }

    private fun miles(n: Int) = n * METERS_PER_MILE

    /** The weeks of each zone's quality sessions, read from the sessions' work steps. */
    private fun qualityWeeksByZone(plan: GeneratedPlan): Map<Zone, List<Int>> =
        plan.workouts
            .filter { it.kind == WorkoutKind.QUALITY }
            .flatMap { w -> qualityZones(w, plan.bands).map { it to w.weekIndex } }
            .groupBy({ it.first }, { it.second })

    /** Zones of a workout's work steps; recoveries, warm-ups and strides do not make a session. */
    private fun qualityZones(
        workout: PlannedWorkout,
        bands: MethodBands,
    ): Set<Zone> =
        PlanFixtures
            .leaves(workout)
            .filter { it.intensity == StepIntensity.INTERVAL }
            .mapNotNull { PlanFixtures.zoneOf(it, bands) }
            .toSet()

    companion object {
        // Week volumes land within strides and tenth-of-a-mile rounding of their level.
        private const val HALF_MILE = METERS_PER_MILE / 2

        private val CEILING_FACTORS = listOf(1.0, 1.6, 3.0)

        private fun cases(weeks: List<Int>): List<Arguments> =
            (3..7).flatMap { runs ->
                weeks.flatMap { w ->
                    // The marathon is where race week can outweigh the last training week (AC 69).
                    listOf(TEN_K_M, MARATHON_M).flatMap { race -> CEILING_FACTORS.map { Arguments.of(runs, w, race, it) } }
                }
            }

        @JvmStatic
        fun grid(): List<Arguments> = cases(listOf(6, 7, 8, 12, 18, 30))

        @JvmStatic
        fun shortGrid(): List<Arguments> = cases(listOf(6, 7, 8))
    }
}
