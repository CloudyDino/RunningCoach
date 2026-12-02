package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SinglesGeneratorTest {
    private val method = SinglesMethod()

    private fun plan(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) = PlanFixtures.plan(PlanFixtures.request(method, weeks = weeks, runsPerWeek = runs, raceDistanceM = raceDistanceM), ceilingFactor)

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `race-week running outside the race is at most 70 percent of the week before (AC 70)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val raceWeek = weeks - 1

        val easy = plan.weekVolumeExcludingRace(raceWeek)
        val before = plan.weekVolume(raceWeek - 1)
        assertTrue(easy <= 0.70 * before, "race week $easy s vs previous $before s")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `every step but the race is timed and the race is a km distance (AC 71)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)

        for (workout in plan.workouts.filter { it.kind != WorkoutKind.RACE }) {
            PlanFixtures.leaves(workout).forEach {
                assertTrue(it.durationSec != null && it.distanceM == null && it.distanceUnit == null, "untimed step $it")
            }
        }
        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        val raceLine = race.description.lines().single { it.startsWith("- ${StepLabels.RACE} ") }
        assertTrue(Regex("""^- race \d+(\.\d+)?km """).containsMatchIn(raceLine), raceLine)
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `no step is at I or R pace (AC 72)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)

        assertNull(plan.bands.i)
        assertNull(plan.bands.r)
        for (leaf in plan.workouts.flatMap(PlanFixtures::leaves)) {
            assertTrue(PlanFixtures.zoneOf(leaf, plan.bands) !in setOf(Zone.I, Zone.R), "I/R step $leaf")
            assertTrue(!leaf.hasLabel(StepLabels.I) && !leaf.hasLabel(StepLabels.R), "I/R label $leaf")
        }
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `a week holds at most 2 sub-T sessions at 5 runs or fewer and 3 at 6 or 7 (AC 73)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val limit = if (runs <= 5) 2 else 3

        for ((week, workouts) in plan.workouts.groupBy { it.weekIndex }) {
            val sessions =
                workouts.filter { w ->
                    w.kind != WorkoutKind.RACE && PlanFixtures.leaves(w).any { PlanFixtures.zoneOf(it, plan.bands) == Zone.SUB_T }
                }
            assertTrue(sessions.size <= limit, "week $week has ${sessions.size} sub-T sessions")
            assertEquals(sessions, workouts.filter { it.kind == WorkoutKind.QUALITY }, "week $week quality sessions are the sub-T ones")
        }
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `easy and long runs open with the heart-rate note`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)

        for (workout in plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }) {
            assertEquals(SinglesPlanBuilder.EASY_NOTE, workout.description.lines().first(), workout.name)
        }
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `each sub-T rep length runs at its own band (AC 74)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val bandByRep = mapOf(180 to plan.bands.subT3, 360 to plan.bands.subT6, 600 to plan.bands.subT10)

        val reps = plan.workouts.flatMap(PlanFixtures::leaves).filter { it.hasLabel(StepLabels.SUB_T) }
        reps.forEach { assertEquals(bandByRep.getValue(checkNotNull(it.durationSec)), it.pace, "AC 74 $it") }
        if (weeks >= 12) assertEquals(bandByRep.keys, reps.map { it.durationSec }.toSet(), "every rep length appears")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `weekly volume never rises more than 10 percent week over week (COR-3)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val volumes = (0 until weeks - 1).map { PlanFixtures.weekStepVolume(plan, it, VolumeUnit.TIME_SEC) }

        volumes.zipWithNext().forEachIndexed { week, (before, after) ->
            assertTrue(after <= 1.10 * before, "week ${week + 1} $after s rises over 10% on $before s")
        }
    }

    @ParameterizedTest(name = "{0} weeks")
    @ValueSource(ints = [6, 7, 10, 14, 18, 22, 26, 30])
    fun `the ceiling level is held into race week, not reached in its last week (COR-3)`(weeks: Int) {
        val ceiling = 600.0 * 60
        val plan = PlanFixtures.planAt(PlanFixtures.request(method, weeks = weeks, runsPerWeek = 6), ceiling)
        val volumes = (0 until weeks - 1).map { PlanFixtures.weekStepVolume(plan, it, VolumeUnit.TIME_SEC) }
        val atCeiling = volumes.count { it >= ceiling - 2 * 60 }

        assertTrue(volumes.last() >= ceiling - 2 * 60, "last training week at the ceiling: $volumes")
        // Levels spread evenly: the top level lasts as long as any other, at least the plan's share of 4 weeks.
        assertTrue(atCeiling >= minOf(4, (weeks - 1) / 4), "ceiling held $atCeiling weeks: $volumes")
    }

    companion object {
        @JvmStatic
        fun grid(): List<Arguments> =
            (3..7).flatMap { runs ->
                listOf(6, 12, 30).flatMap { weeks ->
                    listOf(TEN_K_M, MARATHON_M).flatMap { race -> listOf(1.0, 1.3).map { Arguments.of(runs, weeks, race, it) } }
                }
            }
    }
}
