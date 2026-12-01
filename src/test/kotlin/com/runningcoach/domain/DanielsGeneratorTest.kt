package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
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
        ceilingFactor: Double,
    ) = PlanFixtures.plan(PlanFixtures.request(method, weeks = weeks, runsPerWeek = runs), ceilingFactor)

    @ParameterizedTest(name = "runs={0} weeks={1} ceiling×{2}")
    @MethodSource("grid")
    fun `each session's T, I and R distance stays within its share of the week (AC 62, 63, 64)`(
        runs: Int,
        weeks: Int,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, ceilingFactor)

        for (workout in plan.workouts.filter { it.kind != WorkoutKind.RACE }) {
            for ((zone, cap) in method.sessionZoneCaps) {
                val distance = PlanFixtures.zoneVolume(workout, zone, plan.bands, VolumeUnit.DISTANCE_M)
                val limit = cap * plan.weekVolume(workout.weekIndex)
                assertTrue(distance <= limit, "$zone $distance m > $limit m in $workout")
            }
        }
    }

    @ParameterizedTest(name = "runs={0} weeks={1} ceiling×{2}")
    @MethodSource("grid")
    fun `a week holds at most one T or I session and strides are not one (AC 66)`(
        runs: Int,
        weeks: Int,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, ceilingFactor)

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

    @ParameterizedTest(name = "runs={0} weeks={1} ceiling×{2}")
    @MethodSource("grid")
    fun `R weeks precede I weeks, which precede T weeks (AC 67)`(
        runs: Int,
        weeks: Int,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, ceilingFactor)
        val weeksByZone =
            plan.workouts
                .filter { it.kind == WorkoutKind.QUALITY }
                .flatMap { w -> qualityZones(w, plan.bands).map { it to w.weekIndex } }
                .groupBy({ it.first }, { it.second })
        val r = weeksByZone[Zone.R].orEmpty()
        val i = weeksByZone[Zone.I].orEmpty()
        val t = weeksByZone[Zone.T].orEmpty()

        assertTrue(t.isNotEmpty(), "T weeks present")
        assertTrue(r.isEmpty() || i.isEmpty() || r.max() < i.min(), "R $r before I $i")
        assertTrue(i.isEmpty() || i.max() < t.min(), "I $i before T $t")
        assertTrue(r.isEmpty() || r.max() < t.min(), "R $r before T $t")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} ceiling×{2}")
    @MethodSource("shortGrid")
    fun `a plan too short for the full template has at least as many T weeks as I weeks (AC 68)`(
        runs: Int,
        weeks: Int,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, ceilingFactor)
        val phaseWeeks = plan.workouts.groupBy({ it.phase }, { it.weekIndex }).mapValues { it.value.toSet().size }

        assertTrue(phaseWeeks.getValue(Phase.T) >= phaseWeeks[Phase.I] ?: 0, "phase weeks $phaseWeeks")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} ceiling×{2}")
    @MethodSource("grid")
    fun `the week 3 weeks before race week peaks and later weeks strictly descend (AC 69)`(
        runs: Int,
        weeks: Int,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, ceilingFactor)
        val volumes = (0 until weeks).map(plan::weekVolume)
        val peak = weeks - 4

        volumes.forEachIndexed { week, v -> assertTrue(v <= volumes[peak], "week $week $v above peak ${volumes[peak]}") }
        for (week in peak + 1 until weeks) {
            assertTrue(volumes[week] < volumes[week - 1], "week $week ${volumes[week]} not below ${volumes[week - 1]}")
        }
    }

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
        private val CEILING_FACTORS = listOf(1.0, 1.6)

        private fun cases(weeks: List<Int>): List<Arguments> =
            (3..7).flatMap { runs -> weeks.flatMap { w -> CEILING_FACTORS.map { Arguments.of(runs, w, it) } } }

        @JvmStatic
        fun grid(): List<Arguments> = cases(listOf(6, 7, 8, 12, 18, 30))

        @JvmStatic
        fun shortGrid(): List<Arguments> = cases(listOf(6, 7, 8))
    }
}
