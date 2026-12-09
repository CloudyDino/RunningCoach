package com.runningcoach.domain

import com.runningcoach.testing.DownWeekChecks
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.spec
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek.MONDAY
import java.time.DayOfWeek.TUESDAY
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Base building and Maintenance plans (SPEC AC 110–121), measured from their steps. */
class NonRacePlanTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a Base plan is the lead-in plus N full weeks, all BASE, with no taper or race (AC 111)`(method: TrainingMethod) {
        PlanFixtures.forEachValidatedStartWeekday(base(method)) { spec ->
            val plan = PlanGenerator.generate(spec)

            assertEquals(spec.leadInWeeks + BASE_WEEKS, plan.weeks.size, "${spec.startDate.toJavaLocalDate()}")
            assertEquals(List(spec.leadInWeeks) { null } + List(BASE_WEEKS) { PlanPhaseName.BASE }, plan.weeks.map { it.phase })
            assertTrue(plan.workouts.none { it.kind == WorkoutKind.RACE })
            assertEquals(
                spec.folderStart
                    .toJavaLocalDate()
                    .plusWeeks(spec.weeks.toLong())
                    .minusDays(1),
                spec.endDate.toJavaLocalDate(),
            )
            assertTrue(plan.workouts.all { it.date in spec.startDate..spec.endDate })
            assertEquals(PlanType.BASE, plan.intent.planType)
            PlanFixtures.assertIntentHolds(plan)
        }
    }

    @ParameterizedTest(name = "{0} {1} weeks")
    @MethodSource("methodsAndBaseWeeks")
    fun `a Base plan builds to its last clean week, no week above its level, its default target the safe-ramp peak (AC 112, 113)`(
        method: TrainingMethod,
        weeks: Int,
    ) {
        val request = base(method, weeks = weeks, ceiling = null)
        val target = checkNotNull(PlanRequestValidator.defaultCeiling(request))
        val spec = spec(request.copy(volumeCeiling = target))
        val unit = method.volumeUnit
        val plan = PlanGenerator.generate(spec)
        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val levels = ProgressionRule.levels(spec.currentVolume, spec.basis.establishedVolume, spec.runsPerWeek, step, weeks)
        // A hill-sprint run counts at the whole units it was planned at, as its reps ride inside them (AC 115).
        val volume = { fullWeek: Int -> PlanFixtures.plannedWeekVolume(plan, spec.weekIndex(fullWeek), unit) }
        val clean = (1..weeks).filterNot { plan.weeks[spec.weekIndex(it)].downWeek }
        val rounding = ProgressionRule.roundingTolerance(unit)
        // AC 113: the safe-ramp peak for N build weeks, week N's level or its runs at the per-run guard, landed within
        // the rounding the generator allows a week.
        // A Daniels Upper week holds no run past 150 minutes ([DanielsBands]).
        val peak =
            PlanFixtures.bandedTarget(
                spec,
                plan.bands,
                minOf(levels[weeks - 1], spec.runsPerWeek * PlanFixtures.perRunGuards(plan)[spec.weekIndex(weeks)]),
            )

        assertTrue(target in peak - rounding - EPSILON..peak + EPSILON, "AC 113 $target for $peak")
        assertTrue(target > spec.currentVolume, "the default target is above the current volume")
        (1..weeks).forEach { assertTrue(volume(it) <= minOf(target, levels[it - 1]) + EPSILON, "AC 112 week $it ${volume(it)}") }
        clean.zipWithNext().filter { (a, b) -> b == a + 1 }.forEach { (a, b) ->
            assertTrue(volume(b) >= volume(a) - EPSILON, "AC 112 week $b ${volume(b)} under week $a ${volume(a)}")
        }
        clean.forEach { assertTrue(volume(clean.last()) >= volume(it) - EPSILON, "AC 112 week $it above the last") }
        assertEquals(target, volume(weeks), rounding, "the plan ends at its target")
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a Base plan held at a ceiling under its levels never falls into its quality weeks (AC 112)`(method: TrainingMethod) {
        // 4 runs from a third of the athlete's volume to a ceiling under it: every week from the first T week holds at the
        // ceiling, its session and hill run landing under the plain easy runs they replace unless the plan rebuilds.
        val volume = PlanFixtures.athleteVolume(method)
        val request =
            base(method, runs = 4, downWeekEvery = 3, ceiling = CEILING_BOUND * volume)
                .withBasis { copy(currentVolume = volume / 3, recentLongestRun = null) }
        val plan = PlanGenerator.generate(spec(request))
        val spec = plan.spec
        val planned = { fullWeek: Int -> PlanFixtures.plannedWeekVolume(plan, spec.weekIndex(fullWeek), method.volumeUnit) }
        val clean = (1..BASE_WEEKS).filterNot { plan.weeks[spec.weekIndex(it)].downWeek }

        assertTrue(planned(BASE_WEEKS) > spec.volumeCeiling - ProgressionRule.roundingTolerance(method.volumeUnit), "held at the ceiling")
        clean.zipWithNext().filter { (a, b) -> b == a + 1 }.forEach { (a, b) ->
            assertTrue(planned(b) >= planned(a) - EPSILON, "AC 112 week $b ${planned(b)} under week $a ${planned(a)}")
        }
        clean.forEach { assertTrue(planned(clean.last()) >= planned(it) - EPSILON, "AC 112 week $it above the last") }
        PlanFixtures.assertIntentHolds(plan)
    }

    @ParameterizedTest(name = "N = {0}")
    @MethodSource("qualityWeeks")
    fun `a Daniels Base plan holds T sessions from week N div 2, every other week but its down weeks, within the T caps (AC 116)`(
        weeks: Int,
        downWeeks: List<Int>,
        qualityWeeks: List<Int>,
    ) {
        val method = DanielsMethod()
        val plan = PlanGenerator.generate(spec(base(method, weeks = weeks, downWeekEvery = 3)))
        val sessions = plan.workouts.filter { it.kind == WorkoutKind.QUALITY }

        assertEquals(downWeeks, plan.weeks.filter { it.downWeek }.map { it.fullWeek })
        assertEquals((weeks / 2..weeks step 2).filter { it !in downWeeks }, qualityWeeks, "the fixture follows AC 116")
        assertEquals(qualityWeeks, sessions.map { plan.spec.fullWeekOf(it.weekIndex) })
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
        val plan = PlanGenerator.generate(spec(base(DanielsMethod(), runs = runs, downWeekEvery = 3)))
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
        for (run in strides) {
            val recovery =
                run.steps
                    .filterIsInstance<RepeatBlock>()
                    .single()
                    .steps
                    .last()
            assertEquals(StepLabels.WALK_BACK, recovery.label, "Daniels strides recovery: $run")
        }
        for (run in hills) {
            assertEquals(WorkoutKind.EASY, run.kind, "$run")
            assertTrue(run !in strides, "AC 115 hills on the strides run: $run")
            val block = run.steps.filterIsInstance<RepeatBlock>().single()
            val (sprint, walk) = block.steps.map { it as LeafStep }
            assertEquals(listOf(HILL_SPRINT_SEC, plan.bands.r), listOf(sprint.durationSec, sprint.pace), "AC 115 $sprint")
            assertEquals(listOf(WALK_BACK_SEC, StepIntensity.REST), listOf(walk.durationSec, walk.intensity), "AC 115 $walk")
            assertEquals(StepLabels.WALK_BACK, walk.label, "Daniels hill-sprint recovery: $run")
        }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Daniels Base week its capped Tuesday leaves two uncapped runs carries no hill sprints on them (AC 39, 115)`() {
        // Runs Tue, Thu and Sun: uncapped, week 3 carries hill sprints; Tuesday capped leaves the long run and Thursday,
        // split evenly, so neither carries an extra.
        val request = base(DanielsMethod(), runs = 3)
        val plain = PlanGenerator.generate(spec(request))
        val plan = PlanGenerator.generate(spec(request.copy(limitedWeekdays = mapOf(kotlinx.datetime.DayOfWeek.TUESDAY to FOUR_HOURS))))
        val hills = { p: GeneratedPlan -> p.workouts.filter { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.HILL_SPRINTS) } } }

        assertTrue(hills(plain).any { plain.spec.fullWeekOf(it.weekIndex) == FIRST_HILL_WEEK }, "the uncapped plan's week 3 carries hills")
        // Every week's capped Tuesday splits it evenly, so no week carries hill sprints on any day, the capped one included.
        assertEquals(emptyList(), hills(plan))
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Singles Base plan has one sub-T session in its quality weeks but its down week, and no strides or hill sprints (AC 116, 117)`() {
        val method = SinglesMethod()
        val plan = PlanGenerator.generate(spec(base(method, downWeekEvery = 4)))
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
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `Base down weeks follow the cycle through F - 1, none in a plan of 8 weeks or fewer (AC 88, 90)`(method: TrainingMethod) {
        // N full weeks and the start weekday: a Tuesday start adds the lead-in, which AC 90 counts.
        val cases = listOf(6, 8, 9, 12, 17).map { it to MONDAY } + listOf(7 to TUESDAY, 8 to TUESDAY, 9 to TUESDAY)
        for ((weeks, startDay) in cases) {
            val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY).with(TemporalAdjusters.nextOrSame(startDay))
            val spec = spec(base(method, weeks = weeks, downWeekEvery = 3).copy(startDate = start.toKotlinLocalDate()))
            val plan = PlanGenerator.generate(spec)
            // A Base plan has no peak to rest for, so its cycle runs on through the week before its last (user, 2026-12-05).
            val expected = if (spec.weeks <= 8) emptyList() else (4..weeks - 1 step 4).toList()
            if (weeks == 17) assertEquals(listOf(4, 8, 12, 16), expected, "the user's 17-week Base plan at N = 3")

            assertEquals(if (startDay == MONDAY) weeks else weeks + 1, spec.weeks, "$weeks weeks from $startDay")
            assertEquals(expected, plan.weeks.filter { it.downWeek }.map { it.fullWeek }, "$weeks weeks from $startDay")
            // Every other week is as with down weeks Off, but for Daniels' hill-sprint reps (AC 95, 115).
            DownWeekChecks.assertDownWeeks(plan, PlanGenerator.generate(spec.copy(downWeekEvery = null)))
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a Maintenance plan is the lead-in plus 16 weeks at its target, all BASE, with no down week (AC 118, 119)`(method: TrainingMethod) {
        val request = maintenance(method, ceiling = null).copy(downWeekEvery = 3)
        val target = PlanRequestValidator.defaultCeiling(request)
        val unit = method.volumeUnit

        assertEquals(request.basis.currentVolume, target, "AC 119 a blank ceiling is the current volume")
        // A ceiling above the current volume still holds the plan there; one below it holds the plan at the ceiling.
        val ceilings = listOf(2 * checkNotNull(target), BELOW_CURRENT * target)
        for (ceiling in ceilings) {
            PlanFixtures.forEachValidatedStartWeekday(request.copy(volumeCeiling = ceiling)) { spec ->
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
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a Maintenance or Post-race plan gets no safe-build notice whatever its ceiling, a Base plan above its peak does (AC 60, 119)`(
        method: TrainingMethod,
    ) {
        val maintenance = maintenance(method, ceiling = null)
        val maintenancePlan =
            PlanGenerator.generate(
                spec(
                    maintenance.copy(
                        volumeCeiling =
                            ABOVE_CURRENT * PlanFixtures.athleteVolume(method),
                    ),
                ),
            )
        val postRace = PlanFixtures.postRaceRequest(method, MARATHON_M)
        val base = base(method, ceiling = null)
        val basePeak = checkNotNull(PlanRequestValidator.defaultCeiling(base))
        val basePlan = PlanGenerator.generate(spec(base.copy(volumeCeiling = ABOVE_CURRENT * basePeak)))

        assertNull(PlanRequestValidator.safeBuildWarning(maintenancePlan, checkNotNull(PlanRequestValidator.defaultCeiling(maintenance))))
        assertNull(
            PlanRequestValidator.safeBuildWarning(
                PlanGenerator.generate(spec(postRace)),
                checkNotNull(PlanRequestValidator.defaultCeiling(postRace)),
            ),
        )
        assertNotNull(PlanRequestValidator.safeBuildWarning(basePlan, basePeak))
    }

    @Test
    fun `a Daniels Maintenance plan holds one session a week, T in weeks 1 and 3 of each block and R in 2 and 4, and strides (AC 120)`() {
        val method = DanielsMethod()
        PlanFixtures.forEachValidatedStartWeekday(maintenance(method)) { spec -> assertMaintenanceRotation(PlanGenerator.generate(spec)) }
    }

    /** AC 120 on a Daniels Maintenance [plan]: its blocks run from full week 1, whatever its lead-in. */
    private fun assertMaintenanceRotation(plan: GeneratedPlan) {
        val method = plan.spec.method
        for (week in plan.weeks) {
            val fullWeek = week.fullWeek ?: continue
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
                val seconds = PlanFixtures.zoneVolume(it, Zone.SUB_T, plan.bands, VolumeUnit.TIME_SEC)
                assertTrue(seconds in 1.0..method.thresholdMaxSecPerSession.toDouble(), "AC 121 $seconds s of sub-T in $it")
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
            assertNull(spec(request).raceDate)
        }
        val raceRequest = PlanFixtures.request(method)
        val noRaceDate = raceRequest.copy(goal = assertIs<PlanGoalInput.Race>(raceRequest.goal).copy(date = null))
        val invalid = assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(noRaceDate))
        assertEquals(listOf(ValidationError(PlanRequestValidator.FIELD_RACE_DATE, "Choose a race date.")), invalid.errors)
        assertEquals(PlanRequestValidator.DEFAULT_BASE_WEEKS, spec(base(method).copy(goal = PlanGoalInput.Base())).fullWeeks)
    }

    private fun base(
        method: TrainingMethod,
        weeks: Int = BASE_WEEKS,
        runs: Int = 5,
        downWeekEvery: Int? = null,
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

    private fun reps(run: PlannedWorkout): Int =
        run.steps
            .filterIsInstance<RepeatBlock>()
            .single()
            .reps

    companion object {
        private const val EPSILON = 1e-6
        private const val BASE_WEEKS = 10
        private const val MAINTENANCE_WEEKS = 16
        private const val HILL_SPRINT_SEC = 10
        private const val WALK_BACK_SEC = 90
        private const val FIRST_HILL_REPS = 2
        private const val FIRST_HILL_WEEK = 3
        private const val FOUR_HOURS = 14_400
        private const val MAX_HILL_REPS = 6
        private const val BLOCK_WEEKS = 4
        private val T_BLOCK_WEEKS = setOf(0, 2)

        // Ceilings as factors: below the current volume (AC 119's min), and above a plan's current volume or peak (AC 60).
        private const val BELOW_CURRENT = 0.8
        private const val CEILING_BOUND = 0.25
        private const val ABOVE_CURRENT = 1.3

        /** Both methods at N = 6, 10 and 30 full weeks, so a regression in B moves the default target (AC 113). */
        @JvmStatic
        fun methodsAndBaseWeeks(): List<Arguments> = PlanFixtures.methods().flatMap { m -> listOf(6, 10, 30).map { Arguments.of(m, it) } }

        /**
         * N, the down weeks every 3 and the T-session weeks of a Daniels Base plan (SPEC AC 116): N = 10 is the AC's
         * fixture, and odd N = 9 tells ⌊N/2⌋ from ⌈N/2⌉; its down weeks run through week 8, B − 1 (re-pinned 2026-12-05).
         */
        @JvmStatic
        fun qualityWeeks(): List<Arguments> =
            listOf(Arguments.of(10, listOf(4, 8), listOf(5, 7, 9)), Arguments.of(9, listOf(4, 8), listOf(6)))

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
