package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.withBasis
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
        stridesRuns.forEach { assertEquals(WorkoutKind.EASY, it.kind, "strides run $it") }
    }

    @ParameterizedTest(name = "runs={0}")
    @ValueSource(ints = [3, 4, 5, 6, 7])
    fun `strides ride on an easy run once its week can keep the method minimum beside them (AC 66)`(runs: Int) {
        // At the minimum ceiling a week's easy runs may be too short to carry strides; at the athlete's volume they are not.
        val volume = PlanFixtures.athleteVolume(method)
        val request =
            PlanFixtures.request(
                method,
                runsPerWeek = runs,
                currentVolume = volume,
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val plan = PlanFixtures.planAt(request, volume)

        val stridesRuns = plan.workouts.filter { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }
        assertTrue(stridesRuns.isNotEmpty())
        stridesRuns.forEach {
            assertEquals(WorkoutKind.EASY, it.kind, "strides run $it")
            assertTrue((it.steps.first() as LeafStep).volume(VolumeUnit.DISTANCE_M) >= method.easyRunMinimum - 1e-6, "strides run $it")
        }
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

        // A plan held under 25 mi a week is in Daniels' Starter band, whose weeks never reach 3 mi of T work.
        if (plan.spec.volumeCeiling < DanielsBands.STARTER_BELOW_M) {
            assertTrue(t.isEmpty(), "no Starter T week: $t")
        } else {
            assertTrue(t.isNotEmpty(), "T weeks present")
        }
        assertTrue(r.isEmpty() || i.isEmpty() || r.max() < i.min(), "R $r before I $i")
        assertTrue(i.isEmpty() || t.isEmpty() || i.max() < t.min(), "I $i before T $t")
        assertTrue(r.isEmpty() || t.isEmpty() || r.max() < t.min(), "R $r before T $t")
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

        // A Starter plan drops its T weeks altogether ([DanielsBands]).
        if (plan.spec.volumeCeiling >= DanielsBands.STARTER_BELOW_M) assertTrue(t.size >= i.size, "T weeks $t, I weeks $i")
    }

    @ParameterizedTest(name = "runs={0} weeks={1} race={2} ceiling×{3}")
    @MethodSource("grid")
    fun `the week before the race distance's taper peaks and later weeks strictly descend (AC 69)`(
        runs: Int,
        weeks: Int,
        raceDistanceM: Double,
        ceilingFactor: Double,
    ) {
        val plan = plan(runs, weeks, raceDistanceM, ceilingFactor)
        // Race week is judged by its training, the race left out.
        val volumes =
            (0 until weeks).map { w ->
                plan.workouts.filter { it.weekIndex == w && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
            }
        val peak = weeks - 2 - checkNotNull(plan.spec.taper).weeks

        volumes.forEachIndexed { week, v -> assertTrue(v <= volumes[peak], "week $week $v above peak ${volumes[peak]}") }
        for (week in peak + 1 until weeks) {
            assertTrue(volumes[week] < volumes[week - 1], "week $week ${volumes[week]} not below ${volumes[week - 1]}")
        }
    }

    @Test
    fun `a 9 mi athlete with a 3 mi longest run gets no week-1 run over 4 mi (AC 57)`() {
        val plan = PlanGenerator.generate(PlanFixtures.rampSpec(miles(9), miles(3), runs = 3, ceiling = miles(30), weeks = 12))

        val week1 = plan.workouts.filter { it.weekIndex == 0 }
        assertEquals(3, week1.size)
        week1.forEach {
            assertTrue(PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) <= miles(4) + 1e-6, "week-1 run $it")
        }
    }

    @Test
    fun `a short recent longest run caps week-1 runs and the plan reports the guarded longest run (AC 56)`() {
        val plan = PlanGenerator.generate(PlanFixtures.rampSpec(miles(30), miles(2), runs = 3, ceiling = miles(60), weeks = 12))

        val runs = plan.workouts.filter { it.weekIndex == 0 }.map { PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) }
        // 2 mi baseline + the 1 mi per-session step.
        runs.forEach { assertTrue(it <= miles(3) + 1e-6, "week-1 run ${it / METERS_PER_MILE} mi") }
        assertEquals(runs.max(), assertNotNull(plan.longestWeek1Run), 1e-6)
    }

    @ParameterizedTest(name = "edited={0} longest={1} m")
    @MethodSource("flooredBaselines")
    fun `an edited current volume or no recent run floors the per-run baseline at current over runs (AC 56)`(
        edited: Boolean,
        longest: Double?,
    ) {
        // A recent longest run read from the four weeks before the plan's week, but not from the 30 days before its first
        // run, so the spike guard has no reference for it (an edited volume beside a short recorded run is below).
        val plan =
            PlanGenerator.generate(
                PlanFixtures
                    .rampSpec(miles(30), longest, runs = 3, ceiling = miles(60), weeks = 12, edited = edited)
                    .withBasis { copy(recentRuns = emptyList()) },
            )

        // Baseline 30 / 3 = 10 mi, so week 1 holds its full 30 mi and no run is shortened by the guard.
        assertEquals(miles(30), PlanFixtures.weekStepVolume(plan, 0, VolumeUnit.DISTANCE_M), HALF_MILE)
        plan.workouts.filter { it.weekIndex == 0 }.forEach {
            assertTrue(PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) <= miles(11) + 1e-6, "week-1 run $it")
        }
        assertNull(plan.longestWeek1Run)
    }

    @Test
    fun `an edited current volume beside a 2 mi run in the 30 days before the plan holds week-1 runs to 2_6 mi`() {
        // The edited 30 mi floors the per-run baseline at 10 mi (AC 56), but the spike guard holds every run to 1.3 times
        // the recorded 2 mi run until the plan's own runs lengthen it.
        val spec = PlanFixtures.rampSpec(miles(30), miles(2), runs = 3, ceiling = miles(60), weeks = 12, edited = true)
        val plan = PlanGenerator.generate(spec)

        plan.workouts.filter { it.weekIndex == 0 }.forEach {
            assertTrue(PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) <= 1.3 * miles(2) + 1e-6, "week-1 run $it")
        }
        PlanFixtures.assertNoRunSpikes(plan)
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a ceiling below current volume starts week 1 at the ceiling and no week passes it (AC 44, 52)`() {
        val plan = PlanGenerator.generate(PlanFixtures.rampSpec(miles(40), miles(12), runs = 5, ceiling = miles(30), weeks = 12))

        assertEquals(miles(30), PlanFixtures.weekStepVolume(plan, 0, VolumeUnit.DISTANCE_M), HALF_MILE)
        (0 until 12).forEach { assertTrue(PlanFixtures.weekStepVolume(plan, it, VolumeUnit.DISTANCE_M) <= miles(30) + 1e-6, "week $it") }
    }

    @Test
    fun `below established volume each regain tier is held 2 weeks, then the build holds 4 weeks (AC 144)`() {
        val spec =
            PlanFixtures.rampSpec(
                miles(20),
                miles(10),
                runs = 5,
                ceiling = PlanFixtures.GENEROUS_CEILING,
                weeks = 16,
                established = miles(40),
            )
        val plan = PlanGenerator.generate(spec)
        // Tiers 1/2 → 3/4 → 1 of 40 mi, then rises of 5 runs × 1 mi from the first week at 40 mi; week B = 15 of the
        // 10K's race-week taper peaks, held at the level week 13 rose to.
        val levels = List(2) { 20 } + List(2) { 30 } + List(4) { 40 } + List(4) { 45 } + List(3) { 50 }

        levels.forEachIndexed { week, level ->
            assertEquals(miles(level), PlanFixtures.weekStepVolume(plan, week, VolumeUnit.DISTANCE_M), HALF_MILE, "full week ${week + 1}")
        }
        val phases = List(2) { PlanPhaseName.BASE } + List(12) { PlanPhaseName.BUILD } + PlanPhaseName.PEAK
        assertEquals(phases + PlanPhaseName.TAPER, plan.weeks.map { it.phase })
        assertEquals((1..16).toList(), plan.weeks.map { it.fullWeek })
    }

    @Test
    fun `a 20 mi athlete with an 8 mi longest run starts at 19 to 21 mi (AC 58)`() {
        val plan = PlanGenerator.generate(PlanFixtures.rampSpec(miles(20), miles(8), runs = 3, ceiling = miles(50), weeks = 12))

        val week1 = PlanFixtures.weekStepVolume(plan, 0, VolumeUnit.DISTANCE_M)
        assertTrue(week1 in miles(19)..miles(21), "week 1 ${week1 / METERS_PER_MILE} mi")
    }

    @Test
    fun `a 20 mi athlete holds 4 weeks at each level and peaks at 26 mi in week 11 before a 10K's race week (AC 145)`() {
        val spec = PlanFixtures.rampSpec(miles(20), miles(8), runs = 3, ceiling = PlanFixtures.GENEROUS_CEILING, weeks = 12)
        val plan = PlanGenerator.generate(spec)
        val levels = List(4) { 20 } + List(4) { 23 } + List(3) { 26 }

        levels.forEachIndexed { week, level ->
            assertEquals(miles(level), PlanFixtures.weekStepVolume(plan, week, VolumeUnit.DISTANCE_M), HALF_MILE, "full week ${week + 1}")
        }
        assertEquals(miles(26), PlanGenerator.safeRampPeak(spec), HALF_MILE)
        val phases = List(4) { PlanPhaseName.BASE } + List(6) { PlanPhaseName.BUILD } + PlanPhaseName.PEAK + PlanPhaseName.TAPER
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

        private const val MINIMUM = 1.0
        private val CEILING_FACTORS = listOf(MINIMUM, 1.6, 3.0)

        private fun cases(weeks: List<Int>): List<Arguments> =
            (3..7).flatMap { runs ->
                weeks.flatMap { w ->
                    // The marathon is where race week can outweigh the last training week (AC 69); each distance tapers
                    // its own way. A 5K's minimum ceiling, 4 mi, holds no session, so its cases start above it.
                    listOf(FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M).flatMap { race ->
                        CEILING_FACTORS.filterNot { race == FIVE_K_M && it == MINIMUM }.map { Arguments.of(runs, w, race, it) }
                    }
                }
            }

        @JvmStatic
        fun grid(): List<Arguments> = cases(listOf(6, 7, 8, 12, 18, 30))

        @JvmStatic
        fun shortGrid(): List<Arguments> = cases(listOf(6, 7, 8))

        // A 2 mi recent longest run is ignored for an edited current volume; with no recent run the floor applies.
        @JvmStatic
        fun flooredBaselines(): List<Arguments> =
            listOf(Arguments.of(true, 2 * METERS_PER_MILE), Arguments.of(false, null), Arguments.of(true, null))
    }
}
