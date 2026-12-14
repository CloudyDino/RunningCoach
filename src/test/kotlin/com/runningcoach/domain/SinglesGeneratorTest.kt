package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.withLongRecentRun
import kotlinx.datetime.toJavaLocalDate
import org.junit.jupiter.api.Test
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
    fun `race-week running outside the race is within its budget and below the week before (AC 55)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        val raceWeek = weeks - 1

        val easy = plan.workouts.filter { it.weekIndex == raceWeek && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
        val before = plan.weekVolume(raceWeek - 1)
        val peak = plan.weekVolume(raceWeek - 3)
        assertTrue(easy < before, "race week $easy s vs previous $before s")
        // A 10K's Copeland race week (Table 3.3) is its normal week less its cuts, the race not counted; a marathon's at
        // most 0.6 of the peak.
        val budget = PlanFixtures.copelandBudget(plan) ?: (0.6 * peak + SECONDS_PER_MINUTE)
        assertTrue(easy <= budget + 1e-6, "race week $easy s vs budget $budget s")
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
        // Race week's sharpener, 2-3 days out, runs its reps at its own paces (Copeland Table 3.3).
        val raceDate = checkNotNull(plan.spec.raceDate?.toJavaLocalDate())
        val sharpener = { w: PlannedWorkout ->
            w.kind == WorkoutKind.QUALITY &&
                w.weekIndex == plan.spec.weeks - 1 &&
                java.time.temporal.ChronoUnit.DAYS
                    .between(w.date.toJavaLocalDate(), raceDate) in 2..3
        }

        val reps =
            plan.workouts
                .filterNot(sharpener)
                .flatMap(PlanFixtures::leaves)
                .filter { it.hasLabel(StepLabels.SUB_T) }
        reps.forEach { assertEquals(bandByRep.getValue(checkNotNull(it.durationSec)), it.pace, "AC 74 $it") }
    }

    @Test
    fun `sub-T rep recoveries say walk`() {
        val volume = PlanFixtures.athleteVolume(method)
        val request =
            PlanFixtures.request(
                method,
                currentVolume = volume,
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val plan = PlanFixtures.planAt(request, volume)
        val recoveries =
            plan.workouts
                .filter { workout -> PlanFixtures.leaves(workout).any { it.hasLabel(StepLabels.SUB_T) } }
                .flatMap { workout ->
                    workout.steps
                        .filterIsInstance<RepeatBlock>()
                        .flatMap { it.steps.filterIsInstance<LeafStep>() }
                        .filter { it.intensity == StepIntensity.REST }
                }

        assertTrue(recoveries.isNotEmpty())
        assertTrue(recoveries.all { it.hasLabel(StepLabels.WALK) }, "$recoveries")
    }

    @ParameterizedTest(name = "runs={0}")
    @ValueSource(ints = [3, 4, 5, 6, 7])
    fun `every sub-T rep length appears once the weeks hold their sessions (AC 74)`(runs: Int) {
        // At the minimum ceiling a week may be too small for any session; at the athlete's volume every week holds them.
        val volume = PlanFixtures.athleteVolume(method)
        val request =
            PlanFixtures.request(
                method,
                runsPerWeek = runs,
                currentVolume = volume,
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val plan = PlanFixtures.planAt(request, volume)

        val reps = plan.workouts.flatMap(PlanFixtures::leaves).filter { it.hasLabel(StepLabels.SUB_T) }
        assertEquals(setOf(180, 360, 600), reps.map { it.durationSec }.toSet(), "every rep length appears")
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
        // The fixture runner has no recorded run, so the spike guard may hold week 1 under its level by its own earlier
        // runs, and week 2 then rises back to it. The progression itself is the plan for a runner with a recent run as
        // long as a week, which the guard leaves alone; the guard only ever lowers a week of it.
        val unguarded = PlanGenerator.generate(plan.spec.withLongRecentRun())
        val volumes = (0 until weeks - 1).map { PlanFixtures.weekStepVolume(unguarded, it, VolumeUnit.TIME_SEC) }

        volumes.zipWithNext().forEachIndexed { week, (before, after) ->
            assertTrue(after <= 1.10 * before, "week ${week + 1} $after s rises over 10% on $before s")
        }
        volumes.forEachIndexed { week, volume ->
            val guarded = PlanFixtures.weekStepVolume(plan, week, VolumeUnit.TIME_SEC)
            assertTrue(guarded <= volume + 1e-6, "week $week $guarded s above $volume s")
        }
        PlanFixtures.assertNoRunSpikes(plan)
    }

    companion object {
        @JvmStatic
        fun grid(): List<Arguments> =
            (3..7).flatMap { runs ->
                listOf(6, 12, 30).flatMap { weeks ->
                    // At 3× the minimum ceiling the weeks hold their sessions; below it they may be easy-only.
                    listOf(TEN_K_M, MARATHON_M).flatMap { race -> listOf(1.0, 1.3, 3.0).map { Arguments.of(runs, weeks, race, it) } }
                }
            }
    }
}
