package com.runningcoach.domain

import com.runningcoach.testing.DownWeekChecks
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Base building and Maintenance plans (SPEC AC 110–121), measured from their steps. */
class NonRacePlanTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a Base plan is the lead-in plus N full weeks, all BASE, with no taper or race (AC 111)`(method: TrainingMethod) {
        forEachStartWeekday(base(method)) { spec ->
            val plan = PlanGenerator.generate(spec)

            assertEquals(spec.leadInWeeks + BASE_WEEKS, plan.weeks.size, "${spec.startDate}")
            assertEquals(List(spec.leadInWeeks) { null } + List(BASE_WEEKS) { PlanPhaseName.BASE }, plan.weeks.map { it.phase })
            assertTrue(plan.workouts.none { it.kind == WorkoutKind.RACE })
            assertEquals(spec.folderStart.plusWeeks(spec.weeks.toLong()).minusDays(1), spec.endDate)
            assertTrue(plan.workouts.all { it.date in spec.startDate..spec.endDate })
            assertEquals(PlanType.BASE, plan.intent.planType)
            assertNull(plan.laterRaceNote)
            PlanFixtures.assertIntentHolds(plan)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a Base plan builds to its last clean week, no week above its level, its default target the safe-ramp peak (AC 112, 113)`(
        method: TrainingMethod,
    ) {
        val request = base(method, ceiling = null)
        val target = PlanRequestValidator.defaultCeiling(request)
        val spec = spec(request.copy(volumeCeiling = target))
        val unit = method.volumeUnit
        val plan = PlanGenerator.generate(spec)
        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val levels = ProgressionRule.levels(spec.currentVolume, spec.establishedVolume, spec.runsPerWeek, step, BASE_WEEKS)
        val volume = { fullWeek: Int -> PlanFixtures.weekStepVolume(plan, spec.weekIndex(fullWeek), unit) }
        val clean = (1..BASE_WEEKS).filterNot { plan.weeks[spec.weekIndex(it)].downWeek }
        // Strides and hill sprints ride inside their run's whole units, so a week may land up to the rounding tolerance short.
        val rounding = ProgressionRule.roundingTolerance(unit)

        assertEquals(PlanGenerator.safeRampPeak(spec), target)
        assertTrue(checkNotNull(target) > spec.currentVolume, "the default target is above the current volume")
        (1..BASE_WEEKS).forEach { assertTrue(volume(it) <= minOf(target, levels[it - 1]) + EPSILON, "AC 112 week $it ${volume(it)}") }
        clean.zipWithNext().filter { (a, b) -> b == a + 1 }.forEach { (a, b) ->
            assertTrue(volume(b) >= volume(a) - rounding - EPSILON, "AC 112 week $b ${volume(b)} under week $a ${volume(a)}")
        }
        clean.forEach { assertTrue(volume(clean.last()) >= volume(it) - rounding - EPSILON, "AC 112 week $it above the last") }
        assertEquals(target, volume(BASE_WEEKS), rounding, "the plan ends at its target")
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a 10-week Daniels Base plan holds T sessions in weeks 5, 7 and 9 and down weeks 4 and 8, within the T caps (AC 116)`() {
        val method = DanielsMethod()
        val plan = PlanGenerator.generate(spec(base(method)))
        val sessions = plan.workouts.filter { it.kind == WorkoutKind.QUALITY }

        assertEquals(listOf(4, 8), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        assertEquals(listOf(5, 7, 9), sessions.map { plan.spec.fullWeekOf(it.weekIndex) })
        for (session in sessions) {
            val t = PlanFixtures.zoneVolume(session, Zone.T, plan.bands, method.volumeUnit)
            assertTrue(t > 0.0, "$session")
            assertTrue(t <= method.sessionZoneCaps.getValue(Zone.T) * plan.weekVolume(session.weekIndex) + EPSILON, "AC 116 T cap $session")
            val seconds = PlanFixtures.zoneVolume(session, Zone.T, plan.bands, VolumeUnit.TIME_SEC)
            assertTrue(seconds <= method.thresholdMaxSecPerSession, "AC 116 $seconds s of T in $session")
        }
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0} runs")
    @MethodSource("baseRuns")
    fun `Daniels Base strides start in week 2 and hill sprints in week 3, their reps continuing past skipped weeks (AC 114, 115)`(
        runs: Int,
        hillWeeks: List<Int>,
    ) {
        val plan = PlanGenerator.generate(spec(base(DanielsMethod(), runs = runs)))
        val spec = plan.spec
        val withLabel = { label: String -> plan.workouts.filter { w -> PlanFixtures.leaves(w).any { it.hasLabel(label) } } }
        val fullWeekOf = { w: PlannedWorkout -> spec.fullWeekOf(w.weekIndex) }
        val strides = withLabel(StepLabels.STRIDES)
        val hills = withLabel(StepLabels.HILL_SPRINTS)

        val down = plan.weeks.filter { it.downWeek }.map { it.fullWeek }
        val nonDown = plan.weeks.mapNotNull { it.fullWeek }.filter { it !in down }
        assertEquals(nonDown.filter { it >= 2 }, strides.map(fullWeekOf).filter { it !in down }, "AC 114 one strides run a week")
        assertTrue(strides.none { fullWeekOf(it).let { week -> week == null || week < 2 } }, "AC 114 no strides before week 2")
        assertEquals(hillWeeks, hills.map(fullWeekOf), "AC 115 hill weeks")
        assertEquals(hillWeeks.indices.map { minOf(FIRST_HILL_REPS + it, MAX_HILL_REPS) }, hills.map(::reps), "AC 115 reps")
        for (run in hills) {
            assertEquals(WorkoutKind.EASY, run.kind, "$run")
            assertTrue(run !in strides, "AC 115 hills on the strides run: $run")
            val block = run.steps.filterIsInstance<RepeatBlock>().single()
            val (sprint, walk) = block.steps.map { it as LeafStep }
            assertEquals(listOf(HILL_SPRINT_SEC, plan.bands.r), listOf(sprint.durationSec, sprint.pace), "AC 115 $sprint")
            assertEquals(listOf(WALK_BACK_SEC, StepIntensity.REST), listOf(walk.durationSec, walk.intensity), "AC 115 $walk")
        }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Singles Base plan has one sub-T session in its quality weeks but its down week, and no strides or hill sprints (AC 116, 117)`() {
        val method = SinglesMethod()
        val plan = PlanGenerator.generate(spec(base(method)))
        val sessions = plan.workouts.filter { it.kind == WorkoutKind.QUALITY }

        // Singles' down weeks fall every 5th week, so week 5 is a down week without its session.
        assertEquals(listOf(5), plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        assertEquals(listOf(7, 9), sessions.map { plan.spec.fullWeekOf(it.weekIndex) })
        sessions.forEach {
            val seconds = PlanFixtures.zoneVolume(it, Zone.SUB_T, plan.bands, VolumeUnit.TIME_SEC)
            assertTrue(seconds in 1.0..method.thresholdMaxSecPerSession.toDouble(), "AC 116 $seconds s of sub-T in $it")
        }
        val extras = setOf(StepLabels.STRIDES, StepLabels.HILL_SPRINTS)
        assertTrue(plan.workouts.flatMap(PlanFixtures::leaves).none { leaf -> extras.any(leaf::hasLabel) }, "AC 117")
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `Base down weeks fall every N full weeks through F - 2, none in a plan of 8 weeks or fewer (AC 88, 90)`(method: TrainingMethod) {
        for (weeks in listOf(6, 8, 9, 12)) {
            val spec = spec(base(method, weeks = weeks, downWeekEvery = 3))
            val plan = PlanGenerator.generate(spec)
            val expected = if (weeks <= 8) emptyList() else (4..weeks - 2 step 4).toList()

            assertEquals(expected, plan.weeks.filter { it.downWeek }.map { it.fullWeek }, "$weeks weeks")
            // Singles weeks have no hill sprints, so every other week is as with down weeks Off (AC 95).
            if (method.id == MethodId.SINGLES) DownWeekChecks.assertDownWeeks(plan, PlanGenerator.generate(spec.copy(downWeekEvery = null)))
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a Maintenance plan is the lead-in plus 16 weeks at its target, all BASE, with no down week (AC 118, 119)`(method: TrainingMethod) {
        val request = maintenance(method, ceiling = null).copy(downWeekEvery = 3)
        val target = PlanRequestValidator.defaultCeiling(request)
        val unit = method.volumeUnit

        assertEquals(request.currentVolume, target, "AC 119 a blank ceiling is the current volume")
        // A ceiling above the current volume still holds the plan there.
        forEachStartWeekday(request.copy(volumeCeiling = 2 * checkNotNull(target))) { spec ->
            val plan = PlanGenerator.generate(spec)
            val guards = PlanFixtures.perRunGuards(plan)

            assertEquals(spec.leadInWeeks + MAINTENANCE_WEEKS, plan.weeks.size)
            assertEquals(List(spec.leadInWeeks) { null } + List(MAINTENANCE_WEEKS) { PlanPhaseName.BASE }, plan.weeks.map { it.phase })
            assertTrue(plan.weeks.none { it.downWeek } && plan.workouts.none { it.kind == WorkoutKind.RACE })
            for (index in spec.leadInWeeks until spec.weeks) {
                val expected = minOf(spec.volumeCeiling, spec.currentVolume, spec.runsPerWeek * guards[index])
                val volume = PlanFixtures.weekStepVolume(plan, index, unit)
                assertTrue(
                    volume in expected - ProgressionRule.roundingTolerance(unit) - EPSILON..expected + EPSILON,
                    "AC 119 week $index $volume",
                )
            }
            assertEquals(PlanType.MAINTENANCE, plan.intent.planType)
            PlanFixtures.assertIntentHolds(plan)
        }
    }

    @Test
    fun `a Daniels Maintenance plan holds one session a week, T in weeks 1 and 3 of each block and R in 2 and 4, and strides (AC 120)`() {
        val method = DanielsMethod()
        val plan = PlanGenerator.generate(spec(maintenance(method)))

        for (week in plan.weeks) {
            val fullWeek = checkNotNull(week.fullWeek)
            val workouts = plan.workouts.filter { it.weekIndex == week.index }
            val session = workouts.single { it.kind == WorkoutKind.QUALITY }
            // Weeks 1 and 3 of each 4-week block hold T, weeks 2 and 4 R.
            val expected = if ((fullWeek - 1) % BLOCK_WEEKS in T_BLOCK_WEEKS) Zone.T else Zone.R
            val zoneVolume = PlanFixtures.zoneVolume(session, expected, plan.bands, method.volumeUnit)
            assertTrue(zoneVolume > 0.0, "AC 120 week $fullWeek $session")
            assertTrue(
                zoneVolume <= method.sessionZoneCaps.getValue(expected) * plan.weekVolume(week.index) + EPSILON,
                "AC 120 cap $session",
            )
            assertEquals(1, workouts.count { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }, "AC 120 strides")
        }
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0} runs")
    @MethodSource("singlesRuns")
    fun `a Singles Maintenance week holds as many sub-T sessions as a race plan's build week, each within the caps (AC 121)`(runs: Int) {
        val method = SinglesMethod()
        val plan = PlanGenerator.generate(spec(maintenance(method, runs = runs)))
        val raceWeek =
            PlanGenerator.generate(
                spec(PlanFixtures.request(method, runsPerWeek = runs, currentVolume = PlanFixtures.athleteVolume(method))),
            )
        val buildWeekSessions =
            raceWeek.workouts
                .filter { it.kind == WorkoutKind.QUALITY }
                .groupBy { it.weekIndex }
                .values
                .maxOf { it.size }

        assertEquals(if (runs <= 5) 2 else 3, buildWeekSessions)
        for (week in plan.weeks) {
            val sessions = plan.workouts.filter { it.weekIndex == week.index && it.kind == WorkoutKind.QUALITY }
            assertEquals(buildWeekSessions, sessions.size, "week ${week.fullWeek}")
            sessions.forEach {
                assertTrue(PlanFixtures.zoneVolume(it, Zone.SUB_T, plan.bands, VolumeUnit.TIME_SEC) <= method.thresholdMaxSecPerSession)
            }
        }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `Base weeks outside 6-30 are a field error, and plans without a race need no race date or distance (AC 110)`() {
        val method = DanielsMethod()
        for (weeks in listOf(5, 31)) {
            val invalid = assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(base(method, weeks = weeks)))
            assertEquals(listOf(ValidationError(PlanRequestValidator.FIELD_WEEKS, "Choose 6 to 30 weeks.")), invalid.errors)
        }
        for (request in listOf(base(method), maintenance(method))) {
            assertNull(spec(request.copy(raceDistanceM = Double.NaN)).raceDate)
        }
        val noRaceDate = PlanFixtures.request(method).copy(raceDate = null)
        val invalid = assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(noRaceDate))
        assertEquals(listOf(ValidationError(PlanRequestValidator.FIELD_RACE_DATE, "Choose a race date.")), invalid.errors)
        assertEquals(PlanRequestValidator.DEFAULT_BASE_WEEKS, spec(base(method).copy(baseWeeks = null)).fullWeeks)
    }

    private fun base(
        method: TrainingMethod,
        weeks: Int = BASE_WEEKS,
        runs: Int = 5,
        downWeekEvery: Int? = method.defaultDownWeekEvery,
        ceiling: Double? = PlanFixtures.GENEROUS_CEILING,
    ): PlanRequest =
        PlanFixtures.request(
            method,
            runsPerWeek = runs,
            ceiling = ceiling,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
            downWeekEvery = downWeekEvery,
            planType = PlanType.BASE,
            baseWeeks = weeks,
        )

    private fun maintenance(
        method: TrainingMethod,
        runs: Int = 5,
        ceiling: Double? = PlanFixtures.athleteVolume(method),
    ): PlanRequest =
        PlanFixtures.request(
            method,
            runsPerWeek = runs,
            ceiling = ceiling,
            currentVolume = PlanFixtures.athleteVolume(method),
            recentLongestRun = PlanFixtures.athleteLongestRun(method),
            planType = PlanType.MAINTENANCE,
        )

    private fun spec(request: PlanRequest): PlanSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

    /** [block] on [request]'s spec started on each weekday of the default start's week, validated as the builder would. */
    private fun forEachStartWeekday(
        request: PlanRequest,
        block: (PlanSpec) -> Unit,
    ) = DayOfWeek.entries.forEach { day ->
        val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY).with(TemporalAdjusters.nextOrSame(day))
        block(spec(request.copy(startDate = start)))
    }

    private fun reps(run: PlannedWorkout): Int =
        run.steps
            .filterIsInstance<RepeatBlock>()
            .single()
            .reps

    companion object {
        private const val EPSILON = 1e-6
        private const val BASE_WEEKS = 10
        private const val MAINTENANCE_WEEKS = 16
        private const val HILL_SPRINT_SEC = 8
        private const val WALK_BACK_SEC = 90
        private const val FIRST_HILL_REPS = 2
        private const val MAX_HILL_REPS = 6
        private const val BLOCK_WEEKS = 4
        private val T_BLOCK_WEEKS = setOf(0, 2)

        @JvmStatic
        fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())

        /**
         * Runs per week and the hill weeks of a 10-week Daniels Base plan: with 5 runs every non-down week from 3; with 3
         * runs a quality week keeps one easy run besides the long run, so only weeks 3, 6 and 10 (SPEC AC 115).
         */
        @JvmStatic
        fun baseRuns(): List<Arguments> = listOf(Arguments.of(5, listOf(3, 5, 6, 7, 9, 10)), Arguments.of(3, listOf(3, 6, 10)))

        @JvmStatic
        fun singlesRuns(): List<Int> = listOf(5, 6)
    }
}
