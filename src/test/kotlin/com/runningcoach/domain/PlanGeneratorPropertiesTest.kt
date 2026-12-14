package com.runningcoach.domain

import com.runningcoach.testing.AwayChecks
import com.runningcoach.testing.DownWeekChecks
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanFixtures.day
import com.runningcoach.testing.PostRaceChecks
import com.runningcoach.testing.withBasis
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Plan-shape properties over a grid of methods, run counts, lengths, unavailable days, long-run and race weekdays,
 * races and ceilings. Volumes are summed from each workout's steps, never read from the generator's own figures.
 */
class PlanGeneratorPropertiesTest {
    @Test
    fun `four-run Singles with a Wednesday long run keeps shape on every start weekday within ten seconds`() {
        val method = SinglesMethod()
        val current = PlanFixtures.athleteVolume(method)
        val case =
            Case(
                method,
                runsPerWeek = 4,
                weeks = 6,
                unavailableDays = emptySet(),
                longRunDay = DayOfWeek.WEDNESDAY,
                raceDay = DayOfWeek.SATURDAY,
                raceDistanceM = FIVE_K_M,
                ceiling = 3.0,
            )
        val request =
            PlanFixtures.request(
                method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                longRunDay = case.longRunDay,
                raceDistanceM = case.raceDistanceM,
                raceDay = case.raceDay,
                ceiling = null,
                currentVolume = current,
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            val base =
                PlanFixtures
                    .planAt(request, minOf(case.ceiling * current, PlanFixtures.GENEROUS_CEILING))
                    .spec
            PlanFixtures.forEachStartWeekday(base) { spec ->
                val plan = PlanGenerator.generate(spec)
                val off = PlanGenerator.generate(spec.copy(downWeekEvery = null))
                assertNoRunSpikes(plan)
                assertNoRunSpikes(off)
                assertPlanShape(case, plan, current, off)
                assertPlanShape(case, off, current)
                assertRaceWeekBudget(plan)
                assertRaceWeekBudget(off)
                DownWeekChecks.assertDownWeeks(plan, off)
                PlanFixtures.assertIntentHolds(plan)
                PlanFixtures.assertIntentHolds(off)
            }
        }
    }

    /** [ceiling] is a factor of the athlete's current weekly volume. */
    data class Case(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val unavailableDays: Set<DayOfWeek>,
        val longRunDay: DayOfWeek,
        val raceDay: DayOfWeek,
        val raceDistanceM: Double,
        val ceiling: Double,
    ) {
        override fun toString() =
            "${method.id} runs=$runsPerWeek weeks=$weeks off=$unavailableDays long=$longRunDay race=$raceDay " +
                "$raceDistanceM m ceiling ×$ceiling"
    }

    /** [miles] is the athlete's current weekly volume, a mile of Singles time at the anchor's easy pace. */
    data class LowVolumeCase(
        val method: TrainingMethod,
        val miles: Int,
        val runsPerWeek: Int,
        val raceDistanceM: Double,
        val weeks: Int,
    ) {
        override fun toString() = "${method.id} $miles mi runs=$runsPerWeek $raceDistanceM m weeks=$weeks"
    }

    /** [every] is the down-week interval, null for Off; [ceiling] is a factor of the athlete's current weekly volume. */
    data class DownWeekCase(
        val method: TrainingMethod,
        val every: Int?,
        val runsPerWeek: Int,
        val weeks: Int,
        val raceDistanceM: Double,
        val ceiling: Double,
    ) {
        override fun toString() = "${method.id} down=$every runs=$runsPerWeek weeks=$weeks $raceDistanceM m ceiling ×$ceiling"
    }

    /**
     * [stretch] names one of [AWAY_STRETCHES]; [ceiling] is a factor of the athlete's current weekly volume. A Base plan
     * runs [weeks] full weeks; a Post-race plan recovers from a marathon the day before the default start. With
     * [downWeeks] the plan has an explicit down-week interval, else none.
     */
    data class AwayCase(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val stretch: String,
        val ceiling: Double,
        val planType: PlanType = PlanType.RACE,
        val downWeeks: Boolean = false,
    ) {
        override fun toString() =
            "${method.id} $planType runs=$runsPerWeek weeks=$weeks $stretch ceiling ×$ceiling${if (downWeeks) " down" else ""}"
    }

    /** A Base plan runs [baseWeeks] full weeks; a Post-race plan recovers from a [raceDistanceM] race. */
    data class PlanTypeCase(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val planType: PlanType,
        val baseWeeks: Int? = null,
        val raceDistanceM: Double? = null,
    ) {
        override fun toString() =
            "${method.id} $planType runs=$runsPerWeek ${baseWeeks?.let { "$it weeks" } ?: raceDistanceM?.let { "$it m" }.orEmpty()}"
    }

    /** [limits] names one of [LIMITS]; plans use an explicit down-week interval. */
    data class LimitedCase(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val limits: String,
    ) {
        override fun toString() = "${method.id} runs=$runsPerWeek weeks=$weeks $limits"
    }

    /** [hours] is the athlete's current weekly running, null for the fixture athlete's. */
    data class TaperCase(
        val method: TrainingMethod,
        val ceilingFactor: Double,
        val raceDistanceM: Double,
        val hours: Int? = null,
    ) {
        override fun toString() = "${method.id} $raceDistanceM m ceiling ×$ceilingFactor${hours?.let { " $it h" }.orEmpty()}"
    }

    /** A race of [raceDistanceM] on [raceDay] for an athlete who runs [weeklyVolume] a week, in [method]'s unit. */
    data class TaperShapeCase(
        val method: TrainingMethod,
        val raceDistanceM: Double,
        val weeklyVolume: Double,
        val raceDay: DayOfWeek,
        val shares: List<Double>,
        val raceWeekShare: Double,
    ) {
        override fun toString() = "${method.id} $raceDistanceM m $weeklyVolume a week $raceDay"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("grid")
    fun `every generated plan keeps the plan-shape properties on every start weekday`(case: Case) {
        val request =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                unavailableDays = case.unavailableDays,
                longRunDay = case.longRunDay,
                raceDistanceM = case.raceDistanceM,
                raceDay = case.raceDay,
                currentVolume = PlanFixtures.athleteVolume(case.method),
                recentLongestRun = PlanFixtures.athleteLongestRun(case.method),
                downWeekEvery = case.method.defaultDownWeekEvery,
            )
        val current = checkNotNull(request.basis.currentVolume)
        val base = PlanFixtures.planAt(request, minOf(case.ceiling * current, PlanFixtures.GENEROUS_CEILING)).spec
        // A start after the base's Monday has the race date and full weeks of the plan started the next Monday.
        val nextMonday =
            PlanGenerator.generate(
                base.copy(
                    startDate =
                        base.startDate
                            .toJavaLocalDate()
                            .plusWeeks(1)
                            .toKotlinLocalDate(),
                    weeks =
                        base.weeks - 1,
                ),
            )

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                val off = PlanGenerator.generate(spec.copy(downWeekEvery = null))
                assertNoRunSpikes(plan)
                assertNoRunSpikes(off)
                assertPlanShape(case, plan, current, off)
                assertPlanShape(case, off, current)
                assertRaceWeekBudget(plan)
                assertRaceWeekBudget(off)
                DownWeekChecks.assertDownWeeks(plan, off)
                PlanFixtures.assertIntentHolds(plan)
                PlanFixtures.assertIntentHolds(off)
                if (spec.startDate != base.startDate) {
                    assertEquals(taperAndRaceWeeks(nextMonday), taperAndRaceWeeks(plan), "AC 135 taper and race weeks")
                }
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.toJavaLocalDate().dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("downWeekGrid")
    fun `down weeks keep their placement, size and content on every start weekday, with no check finding or FAIL (AC 194)`(
        case: DownWeekCase,
    ) {
        val current = PlanFixtures.athleteVolume(case.method)
        val request =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                raceDistanceM = case.raceDistanceM,
                currentVolume = current,
                recentLongestRun = PlanFixtures.athleteLongestRun(case.method),
                downWeekEvery = case.every,
            )
        val base = PlanFixtures.planAt(request, minOf(case.ceiling * current, PlanFixtures.GENEROUS_CEILING)).spec

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                DownWeekChecks.assertDownWeeks(plan, PlanGenerator.generate(spec.copy(downWeekEvery = null)))
                PlanFixtures.assertIntentHolds(plan)
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.toJavaLocalDate().dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("awayGrid")
    fun `away stretches keep every away and return rule on every start weekday, with no check finding or FAIL (AC 195)`(case: AwayCase) {
        val current = PlanFixtures.athleteVolume(case.method)
        val plain =
            if (case.planType == PlanType.POST_RACE) {
                PlanFixtures.postRaceRequest(case.method, MARATHON_M, runsPerWeek = case.runsPerWeek)
            } else {
                PlanFixtures.request(
                    case.method,
                    weeks = case.weeks,
                    runsPerWeek = case.runsPerWeek,
                    currentVolume = current,
                    recentLongestRun = PlanFixtures.athleteLongestRun(case.method),
                    ceiling = minOf(case.ceiling * current, PlanFixtures.GENEROUS_CEILING),
                    planType = case.planType,
                    baseWeeks = case.weeks.takeIf { case.planType == PlanType.BASE },
                    downWeekEvery = explicitDownWeekInterval(case.method).takeIf { case.downWeeks },
                )
            }
        val plainSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(plain)).spec
        val stretches = AWAY_STRETCHES.getValue(case.stretch)(plainSpec.peakWeekIndex + 1, plainSpec.endDate.toJavaLocalDate())
        val request = plain.copy(availability = PlanFixtures.away(*stretches.toTypedArray()))
        val base = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "AC 48").spec

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                val unheld = PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE))
                assertNoRunSpikes(plan)
                assertNoRunSpikes(unheld)
                val recent =
                    spec.basis.recentLongestRun ?: (spec.currentVolume / spec.runsPerWeek)
                val guarded =
                    PlanGenerator.generate(
                        spec.copy(
                            basis =
                                spec.basis.copy(
                                    recentRuns = listOf(RunVolume(spec.startDate.minus(1, DateTimeUnit.DAY), recent)),
                                ),
                        ),
                    )
                assertNoRunSpikes(guarded)
                AwayChecks.assertAwayPlan(plan, unheld)
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.toJavaLocalDate().dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("limitedGrid")
    fun `limited days and weekdays keep every limited-day rule on every start weekday, with no check finding or FAIL (AC 197)`(
        case: LimitedCase,
    ) {
        val plain =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                currentVolume = PlanFixtures.athleteVolume(case.method),
                recentLongestRun = PlanFixtures.athleteLongestRun(case.method),
                ceiling = PlanFixtures.athleteVolume(case.method),
                downWeekEvery = explicitDownWeekInterval(case.method),
            )
        val peak = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(plain)).spec.peakWeekIndex
        val (availability, limitedWeekdays) = LIMITS.getValue(case.limits)(peak)
        val request =
            plain.copy(
                availability = availability,
                limitedWeekdays =
                    limitedWeekdays.mapKeys {
                        kotlinx.datetime.DayOfWeek.valueOf(it.key.name)
                    },
            )
        val base = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                assertNoRunSpikes(plan)
                // A limited weekday is part of the run pattern, not a limited day (SPEC AC 233), so it stays in the plan
                // the dated limited days are measured against.
                AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
                if (limitedWeekdays.isNotEmpty()) {
                    val downWeeks = { p: GeneratedPlan -> p.weeks.filter { it.downWeek }.map { it.index } }
                    val noLimitedWeekday = PlanGenerator.generate(spec.copy(limitedWeekdays = emptyMap()))
                    val expected = downWeeks(noLimitedWeekday)
                    val actual = downWeeks(plan)
                    assertTrue((actual - expected).isEmpty(), "AC 197 added down weeks $actual over $expected")
                    val missing = expected - actual
                    if (missing.isNotEmpty()) {
                        val unit = ProgressionRule.roundingUnit(spec.method.volumeUnit, DistanceUnit.MI)
                        val minimumUnits = VolumeMath.ceilUnits(spec.method.easyRunMinimum, unit)
                        missing.forEach { index ->
                            val fullWeek = checkNotNull(spec.fullWeekOf(index))
                            val previous = spec.weekIndex(fullWeek - 1)
                            val runs =
                                plan.workouts.filter { it.weekIndex == previous && it.kind != WorkoutKind.RACE }
                            val previousVolume = runs.sumOf { PlanFixtures.stepVolume(it, spec.method.volumeUnit) }
                            val previousLong =
                                runs.singleOrNull { it.kind == WorkoutKind.LONG }?.let {
                                    PlanFixtures.stepVolume(it, spec.method.volumeUnit)
                                }
                            assertNull(
                                DownWeeks.size(previousVolume, previousLong, unit, minimumUnits),
                                "AC 197 down week $fullWeek was too small after its limited-day cap",
                            )
                        }
                    }
                }
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.toJavaLocalDate().dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("planTypeGrid")
    fun `every plan type keeps its shape, the method minimum, the per-run guard and the long-run share on every start weekday (AC 196)`(
        case: PlanTypeCase,
    ) {
        val method = case.method
        for (day in DayOfWeek.entries) {
            val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY).with(TemporalAdjusters.nextOrSame(day))
            try {
                val request =
                    if (case.planType == PlanType.POST_RACE) {
                        PlanFixtures.postRaceRequest(method, checkNotNull(case.raceDistanceM), start, case.runsPerWeek)
                    } else {
                        // A blank ceiling: the Base target and the Maintenance volume take their defaults (AC 113, 119).
                        val blank =
                            PlanFixtures
                                .request(
                                    method,
                                    runsPerWeek = case.runsPerWeek,
                                    ceiling = null,
                                    currentVolume = PlanFixtures.athleteVolume(method),
                                    recentLongestRun = PlanFixtures.athleteLongestRun(method),
                                    downWeekEvery = explicitDownWeekInterval(method),
                                    planType = case.planType,
                                    baseWeeks = case.baseWeeks,
                                ).copy(startDate = start.toKotlinLocalDate())
                        blank.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(blank))
                    }
                val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
                val plan = PlanGenerator.generate(spec)
                val off = PlanGenerator.generate(spec.copy(downWeekEvery = null))
                assertNoRunSpikes(plan)
                assertNoRunSpikes(off)
                val recent =
                    spec.basis.recentLongestRun ?: (spec.currentVolume / spec.runsPerWeek)
                val guarded =
                    PlanGenerator.generate(
                        spec.copy(
                            basis =
                                spec.basis.copy(
                                    recentRuns = listOf(RunVolume(spec.startDate.minus(1, DateTimeUnit.DAY), recent)),
                                ),
                        ),
                    )
                assertNoRunSpikes(guarded)
                assertPlanTypeShape(case, plan, off)
                when (case.planType) {
                    PlanType.BASE -> {
                        assertBase(plan)
                        DownWeekChecks.assertDownWeeks(plan, off)
                    }
                    PlanType.MAINTENANCE -> assertMaintenance(plan)
                    PlanType.POST_RACE -> PostRaceChecks.assertRecoveryPlan(plan)
                    PlanType.RACE -> error("The plan-type axis holds no race plan")
                }
                PlanFixtures.assertIntentHolds(plan)
            } catch (e: AssertionError) {
                throw AssertionError("start $day: ${e.message}", e)
            }
        }
    }

    private fun assertNoRunSpikes(plan: GeneratedPlan) {
        val history =
            RunSpikeGuard.withPostRace(plan.spec.basis.recentRuns, plan.intent, plan.spec.method.volumeUnit).toMutableList()
        plan.workouts.sortedBy { it.date }.forEach { run ->
            if (run.kind != WorkoutKind.RACE) {
                assertTrue(
                    RunSpikeGuard.passes(run.date, run.volume, history),
                    "${plan.spec.method.id} ${run.date} ${run.volume} exceeds 1.3× the past 30 days' longest",
                )
            }
            history += RunVolume(run.date, run.volume)
        }
    }

    /**
     * What every plan without a race keeps (AC 111, 118, 126, 196): no race, every workout from the start date through
     * the plan's last day, every full week BASE, no later-race note, every easy and long run at the method minimum and
     * within the per-run guard ([off] holds each down week's replaced week), and no long run past the share in more
     * than the method's non-consecutive exceptions.
     */
    private fun assertPlanTypeShape(
        case: PlanTypeCase,
        plan: GeneratedPlan,
        off: GeneratedPlan,
    ) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        assertEquals(case.planType, plan.intent.planType)
        assertNull(plan.laterRaceNote, "AC 49")
        assertTrue(plan.workouts.none { it.kind == WorkoutKind.RACE }, "no race")
        plan.workouts.forEach {
            assertTrue(it.date in spec.startDate..spec.endDate, "AC 128 outside the plan: $it")
        }
        assertEquals(plan.workouts.sortedBy { it.day }, plan.workouts, "workouts in day order")
        assertEquals(List(spec.leadInWeeks) { null } + List(spec.fullWeeks) { PlanPhaseName.BASE }, plan.weeks.map { it.phase }, "phases")
        plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }.forEach {
            assertTrue((it.steps.first() as LeafStep).volume(unit) >= method.easyRunMinimum - 1e-6, "method minimum: $it")
        }
        val guards = PlanFixtures.perRunGuards(plan, off)
        plan.workouts.forEach {
            assertTrue(PlanFixtures.stepVolume(it, unit) <= guards[it.weekIndex] + 1e-6, "per-run guard ${guards[it.weekIndex]}: $it")
        }
        val shareExceeded =
            (spec.leadInWeeks until spec.weeks).filter { week ->
                val workouts = plan.workouts.filter { it.weekIndex == week }
                val long = workouts.singleOrNull { it.kind == WorkoutKind.LONG } ?: return@filter false
                !method.longRunPassesShare(PlanFixtures.stepVolume(long, unit), workouts.map { PlanFixtures.stepVolume(it, unit) })
            }
        assertTrue(shareExceeded.size <= method.longRunExceptionAllowance, "long-run share exceeded in $shareExceeded")
        assertTrue(shareExceeded.zipWithNext().none { (a, b) -> b == a + 1 }, "consecutive long-run share exceptions $shareExceeded")
    }

    /**
     * AC 111–117: N full weeks, each at most the smaller of the target and its level and building to the last clean week;
     * one session in exactly the quality weeks; Daniels one strides run in every non-down week from week 2 and hill
     * sprints in every non-down week from week 3 with two easy runs besides the long run, their reps 2 up to 6; Singles
     * neither. Full weeks are numbered from the lead-in's end, so every start weekday is checked the same way.
     */
    private fun assertBase(plan: GeneratedPlan) {
        val spec = plan.spec
        val unit = spec.method.volumeUnit
        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val levels = ProgressionRule.levels(spec.currentVolume, spec.basis.establishedVolume, spec.runsPerWeek, step, spec.fullWeeks)
        // A hill-sprint run counts at the whole units it was planned at, as its reps ride inside them (AC 115).
        val volume = { fullWeek: Int -> PlanFixtures.plannedWeekVolume(plan, spec.weekIndex(fullWeek), unit) }
        val down = plan.weeks.filter { it.downWeek }.mapNotNull { it.fullWeek }
        val clean = (1..spec.fullWeeks).filterNot { it in down }
        val hasLabel = { w: PlannedWorkout, label: String -> PlanFixtures.leaves(w).any { it.hasLabel(label) } }
        val fullWeekOf = { w: PlannedWorkout -> spec.fullWeekOf(w.weekIndex) }

        (1..spec.fullWeeks).forEach {
            assertTrue(volume(it) <= minOf(spec.volumeCeiling, levels[it - 1]) + 1e-6, "AC 112 week $it ${volume(it)}")
        }
        clean.zipWithNext().filter { (a, b) -> b == a + 1 }.forEach { (a, b) ->
            assertTrue(volume(b) >= volume(a) - 1e-6, "AC 112 week $b under week $a")
        }
        clean.forEach { assertTrue(volume(clean.last()) >= volume(it) - 1e-6, "AC 112 week $it above the last") }
        val firstQuality = spec.fullWeeks / 2
        val quality = plan.workouts.filter { it.kind == WorkoutKind.QUALITY }
        val qualityWeeks = clean.filter { it >= firstQuality && (it - firstQuality) % 2 == 0 }
        assertEquals(qualityWeeks, quality.map(fullWeekOf), "AC 116 one session in exactly the quality weeks")
        val strides = plan.workouts.filter { hasLabel(it, StepLabels.STRIDES) }
        val hills = plan.workouts.filter { hasLabel(it, StepLabels.HILL_SPRINTS) }
        when (spec.method.id) {
            MethodId.DANIELS -> {
                // A down week may carry strides too (AC 93), at most one.
                strides.forEach { assertTrue((fullWeekOf(it) ?: 0) >= 2, "AC 114 $it") }
                assertEquals(clean.filter { it >= 2 }, strides.map(fullWeekOf).filter { it !in down }, "AC 114 one strides run a week")
                hills.forEach { assertTrue((fullWeekOf(it) ?: 0) >= 3 && fullWeekOf(it) !in down && it !in strides, "AC 115 $it") }
                // Every non-down week from week 3 with two easy runs besides the long run carries them (AC 115).
                val twoEasy = { week: Int -> plan.workouts.count { fullWeekOf(it) == week && it.kind == WorkoutKind.EASY } >= 2 }
                assertEquals(clean.filter { it >= 3 && twoEasy(it) }, hills.map(fullWeekOf), "AC 115 hill weeks")
                val reps =
                    hills.map {
                        it.steps
                            .filterIsInstance<RepeatBlock>()
                            .single()
                            .reps
                    }
                assertEquals(reps.indices.map { minOf(2 + it, 6) }, reps, "AC 115 reps")
            }
            MethodId.SINGLES -> assertTrue(strides.isEmpty() && hills.isEmpty(), "AC 117")
        }
    }

    /**
     * AC 118–121: 16 full weeks, no down week, each at its target min(ceiling, current volume, runs × per-run guard)
     * within the rounding; Daniels exactly one session a week, T in odd and R in even weeks, and one strides run; Singles
     * exactly as many as a race plan's build week with the same runs.
     */
    private fun assertMaintenance(plan: GeneratedPlan) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val guards = PlanFixtures.perRunGuards(plan)
        // A Singles race plan's build week with the same runs holds the sessions every Maintenance week does (AC 121).
        val buildWeekSessions =
            PlanGenerator
                .generate(
                    PlanFixtures.spec(PlanFixtures.request(method, runsPerWeek = spec.runsPerWeek, currentVolume = spec.currentVolume)),
                ).workouts
                .filter { it.kind == WorkoutKind.QUALITY }
                .groupBy { it.weekIndex }
                .values
                .maxOf { it.size }
        assertEquals(MAINTENANCE_WEEKS, spec.fullWeeks, "AC 118")
        assertTrue(plan.weeks.none { it.downWeek }, "AC 118 down weeks")
        for (fullWeek in 1..spec.fullWeeks) {
            val index = spec.weekIndex(fullWeek)
            // A Daniels plan's band holds an Upper week's runs to 150 minutes each ([DanielsBands]).
            val expected =
                PlanFixtures.bandedTarget(spec, plan.bands, minOf(spec.volumeCeiling, spec.currentVolume, spec.runsPerWeek * guards[index]))
            val volume = PlanFixtures.weekStepVolume(plan, index, unit)
            assertTrue(
                volume in expected - ProgressionRule.roundingTolerance(unit) - 1e-6..expected + 1e-6,
                "AC 119 week $fullWeek $volume",
            )
            val sessions = plan.workouts.filter { it.weekIndex == index && it.kind == WorkoutKind.QUALITY }
            when (method.id) {
                MethodId.DANIELS -> {
                    val zone = if (fullWeek % 2 == 1) Zone.T else Zone.R
                    assertEquals(1, sessions.size, "AC 120 week $fullWeek $sessions")
                    sessions.forEach { assertTrue(PlanFixtures.zoneVolume(it, zone, plan.bands, unit) > 0.0, "AC 120 week $fullWeek $it") }
                    val strides =
                        plan.workouts.count { w ->
                            w.weekIndex == index &&
                                PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) }
                        }
                    assertEquals(1, strides, "AC 120 strides week $fullWeek")
                }
                MethodId.SINGLES -> assertEquals(buildWeekSessions, sessions.size, "AC 121 week $fullWeek $sessions")
            }
        }
    }

    /** Every [WorkoutKind], date and volume in [plan]'s taper weeks and race week. */
    private fun taperAndRaceWeeks(plan: GeneratedPlan): List<Triple<WorkoutKind, LocalDate, Double>> {
        val weeks = plan.weeks.filter { it.phase == PlanPhaseName.TAPER }.map { it.index }
        return plan.workouts.filter { it.weekIndex in weeks }.map { Triple(it.kind, it.date.toJavaLocalDate(), it.volume) }
    }

    /**
     * Race week's budget, for every method and race distance: a Copeland race week (Singles 5K, 10K and half; Tables 3.3
     * and 3.5) runs at most its normal week less its cuts, the race not counted ([PlanFixtures.copelandBudget]), and no
     * run, sessions included, longer than the normal easy run; any other race week counts its race (AC 55): its runs
     * before the race, easy runs and sessions alike, total at most the taper's race-week share of the peak less the race,
     * or are shakeouts at the method minimum when the race leaves none, and no run, sessions included, is longer than the
     * last training week's longest easy run.
     */
    private fun assertRaceWeekBudget(plan: GeneratedPlan) {
        val spec = plan.spec
        val unit = spec.method.volumeUnit
        val raceWeek = spec.weeks - 1
        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        val runs = plan.workouts.filter { it.weekIndex == raceWeek && it.kind != WorkoutKind.RACE }
        val peak = PlanFixtures.weekStepVolume(plan, spec.peakWeekIndex, unit)
        val copeland = PlanFixtures.copelandBudget(plan)
        // A race week that keeps its long run (Copeland's 5K week) runs its race in a session's place, so counts it.
        val long = runs.singleOrNull { it.kind == WorkoutKind.LONG }
        val raceCounted = copeland == null || long != null
        val left =
            (copeland ?: (checkNotNull(spec.taper).raceWeekShare * peak)) - if (raceCounted) PlanFixtures.stepVolume(race, unit) else 0.0
        val running = runs.sumOf { PlanFixtures.stepVolume(it, unit) }
        assertTrue(
            running <= maxOf(left, 0.0) + 1e-6 || onlyShakeouts(plan, raceWeek),
            "race week's $running before the race over its budget, $left: $runs",
        )

        val last = plan.workouts.filter { it.weekIndex == raceWeek - 1 && it.kind != WorkoutKind.RACE }
        val longestEasy =
            if (copeland != null) {
                PlanFixtures.normalEasy(plan)
            } else {
                (last.filter { it.kind == WorkoutKind.EASY }.ifEmpty { last }).maxOfOrNull { PlanFixtures.stepVolume(it, unit) } ?: 0.0
            }
        // Sessions included (taper re-review RR-3): a sharpener or session past the cap is shortened or dropped. A long run
        // race week keeps is the peak week's, as built (Singles race-week re-review RR-1).
        runs.filter { it !== long }.forEach {
            assertTrue(PlanFixtures.stepVolume(it, unit) <= longestEasy + 1e-6, "race-week $it longer than $longestEasy")
        }
        long?.let { run ->
            val peakLong = plan.workouts.single { it.weekIndex == spec.peakWeekIndex && it.kind == WorkoutKind.LONG }
            val history =
                RunSpikeGuard
                    .withPostRace(spec.basis.recentRuns, plan.intent, unit)
                    .toMutableList()
                    .apply {
                        addAll(
                            plan.workouts
                                .filter { it.kind != WorkoutKind.RACE && it.date < run.date }
                                .sortedBy { it.date }
                                .map { RunVolume(it.date, it.volume) },
                        )
                    }
            val spikeLimit = RunSpikeGuard.limit(run.date, history)
            val stepLimit = PlanFixtures.perRunGuards(plan)[raceWeek]
            val runLimit = listOfNotNull(stepLimit, spikeLimit).minOrNull() ?: Double.POSITIVE_INFINITY
            val otherRuns = runs.filter { it !== run }.sumOf { PlanFixtures.stepVolume(it, unit) }
            val remainingBudget = (left - otherRuns).coerceAtLeast(0.0)
            val allowedLong = minOf(peakLong.volume, longestEasy, runLimit, remainingBudget)
            if (allowedLong < peakLong.volume - 1e-6) {
                // A race-week long run keeps the peak's size unless one of its run or budget caps is stricter.
                assertTrue(
                    PlanFixtures.stepVolume(run, unit) <= allowedLong + 1e-6,
                    "race-week long run on ${run.date} exceeds its cap $allowedLong",
                )
            } else {
                assertEquals(
                    peakLong.steps,
                    run.steps,
                    "race week's long run is the peak week's; run cap=$allowedLong, peak=${peakLong.volume}",
                )
            }
            assertTrue(
                ChronoUnit.DAYS.between(run.date.toJavaLocalDate(), race.date.toJavaLocalDate()) >=
                    checkNotNull(spec.taper?.raceWeek?.longRunDaysBefore),
                "$run",
            )
        }
    }

    /** The plan-shape properties of [plan]; [off] is the same spec with down weeks Off, which its per-run guard reads. */
    private fun assertPlanShape(
        case: Case,
        plan: GeneratedPlan,
        current: Double,
        off: GeneratedPlan = plan,
    ) {
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val bands = plan.bands
        val raceWeek = spec.weeks - 1
        val nonRace = plan.workouts.filter { it.kind != WorkoutKind.RACE }
        val weekVolume = { week: Int -> PlanFixtures.weekStepVolume(plan, week, unit) }
        val folder = spec.folderStart.toJavaLocalDate()
        val lead = leadInWeeks(spec)

        assertEquals(DayOfWeek.MONDAY, folder.dayOfWeek, "AC 129 folder start")
        assertTrue(
            !folder.isAfter(spec.startDate.toJavaLocalDate()) && folder.plusWeeks(1).isAfter(spec.startDate.toJavaLocalDate()),
            "AC 129 $folder for ${spec.startDate.toJavaLocalDate()}",
        )
        plan.workouts.forEach { assertTrue(it.date >= spec.startDate, "AC 131 before the start: $it") }
        plan.workouts.forEach {
            assertEquals(ChronoUnit.DAYS.between(folder, it.date.toJavaLocalDate()).toInt(), it.day, "AC 131 day offset of $it")
        }
        assertEquals(plan.workouts.sortedBy { it.day }, plan.workouts, "workouts in day order")
        plan.workouts.forEach { assertEquals(PlanFixtures.stepVolume(it, unit), it.volume, 1e-6, "reported volume of $it") }

        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        assertEquals(spec.raceDate, race.date, "AC 56 race date")
        assertEquals(raceWeek, race.weekIndex, "race in the week after the last training week")

        nonRace.forEach {
            assertTrue(
                it.date.toJavaLocalDate().dayOfWeek !in case.unavailableDays,
                "AC 57 ${it.date.toJavaLocalDate().dayOfWeek} unavailable: $it",
            )
        }

        // Full week 1's run days are the schedule's; the lead-in runs on those from the start date on (AC 132).
        val runDays = plan.workouts.filter { it.weekIndex == lead }.map { it.date.toJavaLocalDate().dayOfWeek }
        assertEquals(case.runsPerWeek, runDays.size, "AC 58 runs in full week 1")
        val started = { week: Int, day: DayOfWeek ->
            !folder.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day)).isBefore(spec.startDate.toJavaLocalDate())
        }
        for (week in 0 until raceWeek) {
            val workouts = plan.workouts.filter { it.weekIndex == week }
            assertEquals(
                runDays.filter {
                    started(week, it)
                },
                workouts.map { it.date.toJavaLocalDate().dayOfWeek },
                "AC 58, 132 run days in week $week",
            )
            val longDate = folder.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(case.longRunDay))
            val longExpected =
                ChronoUnit.DAYS.between(longDate, spec.raceDate?.toJavaLocalDate()) >= LONG_RUN_TAPER_DAYS && started(week, case.longRunDay)
            assertEquals(if (longExpected) 1 else 0, workouts.count { it.kind == WorkoutKind.LONG }, "AC 134 long runs in week $week")
        }
        plan.workouts
            .filter {
                it.kind == WorkoutKind.LONG
            }.forEach { assertEquals(case.longRunDay, it.date.toJavaLocalDate().dayOfWeek, "AC 59 $it") }

        // AC 18: the taper keeps the long run and quality sessions clear of the days before the race; a race week that keeps
        // its long run (Copeland's 5K week) keeps it its own number of days clear.
        val raceWeekLongWindow =
            spec.taper
                ?.raceWeek
                ?.longRunDaysBefore
                ?.toLong()
        for (workout in nonRace) {
            val daysBefore = ChronoUnit.DAYS.between(workout.date.toJavaLocalDate(), spec.raceDate?.toJavaLocalDate())
            val longWindow = raceWeekLongWindow?.takeIf { workout.weekIndex == raceWeek } ?: LONG_RUN_TAPER_DAYS
            if (workout.kind == WorkoutKind.LONG) assertTrue(daysBefore >= longWindow, "long run $daysBefore days before the race")
            if (workout.kind ==
                WorkoutKind.QUALITY
            ) {
                assertTrue(daysBefore >= QUALITY_TAPER_DAYS.getValue(spec.method.id), "session $daysBefore days before the race")
            }
        }

        for (week in 0..raceWeek) {
            assertTrue(weekVolume(week) <= spec.volumeCeiling + 1e-6, "AC 52 week $week ${weekVolume(week)} > ${spec.volumeCeiling}")
        }

        // AC 61 on the longest easy or long run of each week, whatever its label; no easy run outruns the long run.
        val runs = { week: Int ->
            plan.workouts.filter {
                it.weekIndex == week &&
                    (it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG)
            }
        }
        val shareExceeded = { week: Int ->
            runs(week).any { PlanFixtures.stepVolume(it, unit) > method.longRunMaxShare * weekVolume(week) + 1e-6 }
        }
        // A partial lead-in week takes no long-run share check (AC 134).
        val exceptions = (lead..raceWeek).filter(shareExceeded)
        assertTrue(exceptions.size <= method.longRunExceptionAllowance, "AC 61 longest-run share exceeded in $exceptions")
        assertTrue(exceptions.zipWithNext().none { (a, b) -> b == a + 1 }, "AC 61 consecutive exceptions $exceptions")
        // Only the taper week and race week may take an exception; every other week keeps the share outright.
        assertTrue(exceptions.all { it >= raceWeek - 1 }, "longest-run share exceeded before the taper in $exceptions")
        for (week in 0 until raceWeek) {
            val long = runs(week).singleOrNull { it.kind == WorkoutKind.LONG } ?: continue
            runs(week).filter { it.kind == WorkoutKind.EASY }.forEach {
                assertTrue(
                    PlanFixtures.stepVolume(it, unit) <= PlanFixtures.stepVolume(long, unit) + 1e-6,
                    "easy run longer than the long run: $it",
                )
            }
        }

        assertRamp(plan, off, current, weekVolume)

        for (workout in plan.workouts) {
            val thresholdSec = PlanFixtures.zoneVolume(workout, method.thresholdZone, bands, VolumeUnit.TIME_SEC)
            assertTrue(thresholdSec <= method.thresholdMaxSecPerSession, "AC 65 $thresholdSec s of ${method.thresholdZone} in $workout")
        }

        assertEquals(method.bands(Vdot.vdot(FIVE_K_M, 1500.0)), bands, "AC 155 bands from the anchor")
        val raceBand = method.raceBand(spec.anchorVdot, assertIs<PlanGoal.Race>(spec.goal).distanceM)
        assertEquals(listOf(raceBand), PlanFixtures.leaves(race).map { it.pace }, "the race is paced at the predicted race pace")
        val leaves = plan.workouts.flatMap(PlanFixtures::leaves)
        leaves.forEach { assertTrue(it.pace in bands.all() + raceBand, "AC 75 off-method pace on $it") }

        leaves.forEach { leaf ->
            assertEquals(leaf.intensity == StepIntensity.REST, leaf.pace == bands.rest, "AC 141 rest band iff rest intensity: $leaf")
            if (leaf.intensity == StepIntensity.REST) {
                assertTrue(
                    leaf.hasLabel(StepLabels.JOG) || leaf.hasLabel(StepLabels.WALK) || leaf.hasLabel(StepLabels.WALK_BACK),
                    "AC 141 recovery label: $leaf",
                )
            }
            if (leaf.hasLabel(StepLabels.JOG) || leaf.hasLabel(StepLabels.WALK) || leaf.hasLabel(StepLabels.WALK_BACK)) {
                assertEquals(StepIntensity.REST, leaf.intensity, "AC 141 recovery intensity: $leaf")
                assertEquals(bands.rest, leaf.pace, "AC 141 recovery band: $leaf")
            }
        }

        for (workout in plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }) {
            val run = workout.steps.first() as LeafStep
            assertTrue(run.volume(unit) >= method.easyRunMinimum - 1e-9, "easy-run minimum: $workout")
        }
    }

    /** 1 when [spec] starts after its folder Monday, so week 0 is a partial lead-in week, else 0. */
    private fun leadInWeeks(spec: PlanSpec): Int = if (spec.startDate.toJavaLocalDate().dayOfWeek == DayOfWeek.MONDAY) 0 else 1

    /**
     * AC 44-46, 51, 53-56, 81 and 133: week 1 and the lead-in, the rise from week to week, the per-run guard, the
     * peak 3 weeks before race week and the taper shares. The guard counts each down week as [off]'s (SPEC AC 95, 99).
     */
    private fun assertRamp(
        plan: GeneratedPlan,
        off: GeneratedPlan,
        current: Double,
        weekVolume: (Int) -> Double,
    ) {
        val spec = plan.spec
        val unit = spec.method.volumeUnit
        val rounding = ProgressionRule.volumeStep(unit)
        val raceWeek = spec.weeks - 1
        val volumes = (0..raceWeek).map(weekVolume)
        val step = ProgressionRule.perSessionStep(unit, plan.bands.e.fastSecPerMi)
        val baseline =
            ProgressionRule.baselineRun(
                spec.basis.recentLongestRun,
                current,
                spec.runsPerWeek,
                spec.basis.currentVolumeEdited,
                rounding,
                spec.method.easyRunMinimum,
            )
        val lead = leadInWeeks(spec)
        val firstWeekGuard = round(current / rounding) * rounding + step

        // A Daniels week's band holds it under its target where 150 minutes a run binds, or under 40 mi with 3 runs.
        val week1 =
            PlanFixtures.bandedTarget(
                spec,
                plan.bands,
                minOf(current, spec.volumeCeiling, spec.runsPerWeek * ProgressionRule.perRunLimit(baseline, 0.0, step)),
            )
        assertTrue(volumes[lead] <= week1 + rounding, "AC 44 week 1 ${volumes[lead]} over $week1")
        assertTrue(volumes[lead] <= firstWeekGuard + 1e-6, "AC 45 week 1 ${volumes[lead]}")
        // AC 46 compares full week 1 with the lead-in's unprorated volume, or with current volume when it has no runs.
        // Race week is the race plus its AC 55 share, so the rises run through the last training week.
        val training = volumes.dropLast(1)
        val rises =
            if (lead == 0) {
                training
            } else {
                val leadInRuns = plan.workouts.count { it.weekIndex == 0 }
                val share = leadInRuns.toDouble() / spec.runsPerWeek
                assertTrue(volumes[0] <= week1 * share + rounding, "AC 133 lead-in ${volumes[0]} over ${week1 * share}")
                assertTrue(volumes[0] <= firstWeekGuard * share + 1e-6, "AC 45 lead-in ${volumes[0]}")
                listOf(if (leadInRuns == 0) current else volumes[0] / share) + training.drop(1)
            }
        // A down week is no step on the ramp (SPEC AC 180): the week after it rises from the week before it.
        rises.withIndex().filterNot { plan.weeks[it.index].downWeek }.zipWithNext().forEach { (previous, next) ->
            val allowed = maxRise(previous.value, spec.basis.establishedVolume, spec.runsPerWeek, step)
            assertTrue(
                next.value - previous.value <= allowed + rounding,
                "AC 46 rise into week ${next.index}: ${previous.value} to ${next.value}",
            )
        }

        val peak = lead + spec.buildWeeks - 1
        // The levels the plan holds, 3 weeks each for a Daniels race plan short of its needs (SHORT_BUILD_HOLD_WEEKS).
        val levels =
            ProgressionRule.levels(
                current,
                spec.basis.establishedVolume,
                spec.runsPerWeek,
                step,
                spec.buildWeeks,
                spec.buildHoldWeeks,
                NewTerritory.peakWeek(spec),
            )
        val guards = PlanFixtures.perRunGuards(plan, off)
        for (week in 0..raceWeek) {
            val runs =
                plan.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }.map {
                    PlanFixtures.stepVolume(
                        it,
                        unit,
                    )
                }
            val limit = guards[week]
            runs.forEach { assertTrue(it <= limit + 1e-6, "AC 56 week $week run $it above $limit") }
            // A down week is sized from the week before it, its long run capped by that week's (SPEC AC 91, 94, 193).
            if (week in lead..peak && !plan.weeks[week].downWeek) {
                val unbanded = minOf(spec.volumeCeiling, levels[week - lead], spec.runsPerWeek * limit)
                val rule = PlanFixtures.bandedTarget(spec, plan.bands, unbanded)
                val target = if (week < peak) minOf(rule, volumes[peak]) else rule
                assertTrue(volumes[week] <= target + rounding, "AC 144 week ${week - lead + 1}: ${volumes[week]} over $target")
                val long = plan.workouts.singleOrNull { it.weekIndex == week && it.kind == WorkoutKind.LONG }
                if (long != null) {
                    val longVolume = PlanFixtures.stepVolume(long, unit)
                    assertTrue(
                        longVolume >= spec.method.easyRunMinimum - 1e-6,
                        "week $week long run ${long.volume} under the method minimum",
                    )
                }
            }
        }

        val safeRampPeak = PlanGenerator.safeRampPeak(spec)
        (0 until raceWeek).forEach { assertTrue(volumes[it] <= volumes[peak] + 1e-6, "AC 53 week $it ${volumes[it]} above the peak") }
        (peak + 1 until raceWeek).forEach { assertTrue(volumes[it] < volumes[it - 1], "AC 53 week $it not below week ${it - 1}") }
        assertTrue(volumes[peak] <= minOf(spec.volumeCeiling, safeRampPeak) + rounding, "AC 51 peak ${volumes[peak]}")
        if (spec.volumeCeiling > safeRampPeak) volumes.forEach { assertTrue(it <= safeRampPeak + 1e-6, "AC 54 $it above $safeRampPeak") }

        // Each taper week is at most its share of the peak, and at it but for the last training week, which the race's
        // taper windows may cut (COR-2).
        val taper = checkNotNull(spec.taper)
        assertEquals(raceWeek - 1 - taper.weeks, peak, "the peak before the taper weeks")
        taper.weekShares.forEachIndexed { i, share ->
            val week = peak + 1 + i
            if (week < raceWeek - 1) {
                assertTrue(volumes[week] <= share * volumes[peak] + rounding, "AC 55 taper week $week")
            }
            assertTrue(volumes[week] <= share * volumes[peak] + rounding, "AC 55 taper week $week ${volumes[week]}")
        }
        val raceWeekShare = taper.raceWeekShare
        val raceWeekEasy =
            plan.workouts
                .filter {
                    it.weekIndex == raceWeek && it.kind != WorkoutKind.RACE
                }.sumOf { PlanFixtures.stepVolume(it, unit) }
        // A Copeland race week is its normal week less its cuts, its race in the long run's place and not counted, not a share.
        if (taper.raceWeek.easyCuts == null) {
            assertTrue(raceWeekEasy <= raceWeekShare * volumes[peak] + rounding, "AC 55 race week $raceWeekEasy")
        } else {
            assertTrue(raceWeekEasy <= checkNotNull(PlanFixtures.copelandBudget(plan)) + rounding, "Copeland race week $raceWeekEasy")
        }

        assertEquals((0..raceWeek).toList(), plan.weeks.map { it.index }, "one planned week per week")
        assertEquals(List(lead) { null } + (1..raceWeek + 1 - lead).toList(), plan.weeks.map { it.fullWeek }, "AC 144 full weeks")
        assertTrue(plan.weeks.take(lead).all { it.phase == null }, "the lead-in has no phase")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("lowVolumeCases")
    fun `a low current volume generates at the default ceiling from every start weekday with every run at the method minimum`(
        case: LowVolumeCase,
    ) {
        for (day in DayOfWeek.entries) {
            try {
                assertLowVolumePlan(case, day)
            } catch (e: AssertionError) {
                throw AssertionError("start $day: ${e.message}", e)
            }
        }
    }

    private fun assertLowVolumePlan(
        case: LowVolumeCase,
        day: DayOfWeek,
    ) {
        val request = PlanFixtures.requestAtMiles(case.method, case.miles, case.weeks, case.runsPerWeek, case.raceDistanceM, day)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val unit = spec.method.volumeUnit
        val tolerance = ProgressionRule.roundingTolerance(unit) + 1e-6

        for (workout in plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }) {
            val run = workout.steps.first() as LeafStep
            assertTrue(run.volume(unit) >= spec.method.easyRunMinimum - 1e-6, "easy-run minimum: $workout")
        }
        // A race longer than the athlete's current week may itself pass the ceiling; the running around it may not.
        for (week in 0 until spec.weeks) {
            val running =
                plan.workouts.filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }.sumOf {
                    PlanFixtures.stepVolume(
                        it,
                        unit,
                    )
                }
            assertTrue(running <= spec.volumeCeiling + 1e-6, "week $week $running above ${spec.volumeCeiling}")
        }
        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        if (!ProgressionRule.raceLeftOutOfVolume(race.volume, spec.currentVolume)) {
            assertTrue(PlanFixtures.weekStepVolume(plan, spec.weeks - 1, unit) <= spec.volumeCeiling + 1e-6, "race week")
        }
        val week1 = PlanFixtures.weekStepVolume(plan, spec.weekIndex(1), unit)
        assertTrue(week1 <= spec.currentVolume + tolerance, "week 1 $week1 above ${spec.currentVolume}")
        if (spec.leadInWeeks == 1) {
            // AC 133 by the runs the lead-in keeps, as rule 1 prorates it.
            val runs = plan.workouts.count { it.weekIndex == 0 }
            val leadIn = PlanFixtures.weekStepVolume(plan, 0, unit)
            assertTrue(leadIn <= spec.currentVolume * runs / spec.runsPerWeek + tolerance, "lead-in $leadIn over $runs runs")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a Saturday-start lead-in keeps its one long run when a run's share of week 1 reaches the minimum (RR-1)`(method: TrainingMethod) {
        // 5 mi over 5 runs from a Saturday: the lead-in has only Sunday's long run. Its share of 5 mi is a mile, the
        // Daniels minimum, so it keeps it; Singles' 50 min share 10 min a run, under its 20 min minimum, so keeps none.
        val request = PlanFixtures.requestAtMiles(method, 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M, DayOfWeek.SATURDAY)
        val plan = PlanFixtures.generate(request)
        val leadIn = plan.workouts.filter { it.weekIndex == 0 }

        assertEquals(1, plan.spec.leadInWeeks)
        when (method.id) {
            MethodId.DANIELS -> {
                val run = leadIn.single()
                assertEquals(WorkoutKind.LONG to DayOfWeek.SUNDAY, run.kind to run.date.toJavaLocalDate().dayOfWeek)
                assertEquals(METERS_PER_MILE, PlanFixtures.stepVolume(run, method.volumeUnit), 1e-6)
            }
            MethodId.SINGLES -> assertEquals(emptyList(), leadIn)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a lead-in keeps as many runs as its share holds at the minimum, from every start weekday (RR-1)`(method: TrainingMethod) {
        // Lead-in runs by start weekday, Tuesday to Sunday. The run days are Sunday's long run and, over 5 runs, Monday,
        // Tuesday, Wednesday and Friday; over 3 runs, Tuesday and Thursday. A run's share of 8 mi over 3 runs
        // passes either minimum, so the lead-in keeps every started day. 5 mi over 5 runs gives Daniels a mile a run: a
        // Tuesday start keeps 3 of its 4 days, as four runs would start the long run at 30% of 4 mi and leave the
        // easy runs under a mile; Singles' 10 min share is under 20 min, so it keeps none.
        val expected =
            mapOf(
                (5 to 5) to if (method.id == MethodId.DANIELS) listOf(3, 3, 2, 2, 1, 1) else List(6) { 0 },
                (8 to 3) to listOf(3, 2, 2, 1, 1, 1),
            )
        for ((case, counts) in expected) {
            val (miles, runs) = case
            for ((day, count) in DayOfWeek.entries.drop(1).zip(counts)) {
                val request = PlanFixtures.requestAtMiles(method, miles, weeks = 12, runsPerWeek = runs, raceDistanceM = FIVE_K_M, day)
                val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
                val plan = PlanGenerator.generate(spec)
                val leadIn = plan.workouts.filter { it.weekIndex == 0 }
                val label = "$miles mi over $runs runs from $day: $leadIn"
                val unit = method.volumeUnit

                assertEquals(count, leadIn.size, label)
                leadIn.forEach { assertTrue(PlanFixtures.stepVolume(it, unit) >= method.easyRunMinimum - 1e-6, label) }
                val volume = PlanFixtures.weekStepVolume(plan, 0, unit)
                assertTrue(volume <= spec.currentVolume * count / runs + 1e-6, "AC 133 $label")
                // One run sits on the long-run day when it has started, as the lead-in's long run.
                if (count ==
                    1
                ) {
                    assertEquals(
                        WorkoutKind.LONG to DayOfWeek.SUNDAY,
                        leadIn.single().kind to
                            leadIn
                                .single()
                                .date
                                .toJavaLocalDate()
                                .dayOfWeek,
                    )
                }
            }
        }
    }

    @Test
    fun `a lead-in of one run when the long-run day has not started takes the earliest started run day (RR-1)`() {
        // Long run on Wednesday, start Friday: Saturday is the only run day left, and a mile fits on it as an easy run.
        val request =
            PlanFixtures
                .requestAtMiles(DanielsMethod(), 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M, DayOfWeek.FRIDAY)
                .copy(longRunDay = kotlinx.datetime.DayOfWeek.WEDNESDAY)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val leadIn = plan.workouts.filter { it.weekIndex == 0 }

        assertEquals(listOf(DayOfWeek.SATURDAY), desktopSchedule(spec).runDays.filter { it >= DayOfWeek.FRIDAY })
        assertEquals(listOf(WorkoutKind.EASY to DayOfWeek.SATURDAY), leadIn.map { it.kind to it.date.toJavaLocalDate().dayOfWeek })
        assertEquals(METERS_PER_MILE, PlanFixtures.stepVolume(leadIn.single(), spec.method.volumeUnit), 1e-6)
    }

    @Test
    fun `a low-volume lead-in is empty only when a run's share of week 1 is under the method minimum (RR-1)`() {
        for (method in PlanFixtures.methods()) {
            val unit = ProgressionRule.roundingUnit(method.volumeUnit, DistanceUnit.MI)
            for (miles in 5..9) {
                for (runs in 3..5) {
                    for (day in DayOfWeek.entries.drop(1)) {
                        val request = PlanFixtures.requestAtMiles(method, miles, 12, runs, FIVE_K_M, day)
                        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
                        val plan = PlanGenerator.generate(spec)
                        // A run's share of full week 1 (the current volume here) in whole units, float error aside.
                        val share = floor(spec.currentVolume / runs / unit + 1e-6) * unit
                        val empty = plan.workouts.none { it.weekIndex == 0 }

                        assertEquals(share < method.easyRunMinimum - 1e-6, empty, "${method.id} $miles mi over $runs runs from $day")
                    }
                }
            }
        }
    }

    @ParameterizedTest(name = "{0} min")
    @ValueSource(ints = [8, 15])
    fun `a Singles runner whose recent longest run is under 20 min gets a plan with every run at 20 min (COR-4)`(minutes: Int) {
        val singles = SinglesMethod()
        val minute = ProgressionRule.volumeStep(singles.volumeUnit)
        val request =
            PlanFixtures
                .request(singles, runsPerWeek = 5, raceDistanceM = FIVE_K_M, ceiling = null, currentVolume = 100 * minute)
                .withBasis { copy(recentLongestRun = minutes * minute) }
        val default = assertNotNull(PlanRequestValidator.defaultCeiling(request))
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request.copy(volumeCeiling = default))).spec
        val plan = PlanGenerator.generate(spec)

        plan.workouts.filter { it.kind == WorkoutKind.EASY || it.kind == WorkoutKind.LONG }.forEach {
            assertTrue((it.steps.first() as LeafStep).volume(singles.volumeUnit) >= singles.easyRunMinimum - 1e-6, "$it")
        }
    }

    @Test
    fun `a low-volume week keeps the most easy runs that each keep the minimum, so 5 mi over 5 runs keeps 4`() {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val plan = PlanFixtures.generate(request)
        val week1 = plan.workouts.filter { it.weekIndex == plan.spec.weekIndex(1) }

        // 4.9 mi: five runs cannot each take a mile, four can, with a long run of 30% of the week beside three easy runs.
        assertEquals(listOf(WorkoutKind.LONG), week1.filter { it.kind != WorkoutKind.EASY }.map { it.kind }, "$week1")
        assertEquals(3, week1.count { it.kind == WorkoutKind.EASY }, "$week1")
    }

    @Test
    fun `a low-volume Singles week too small for every session keeps as many as fit before going easy-only`() {
        val request = PlanFixtures.requestAtMiles(SinglesMethod(), 9, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val sessionDays = desktopSchedule(spec).qualityDays.size
        val sessions =
            (spec.weekIndex(1)..spec.peakWeekIndex).map { week ->
                plan.workouts.count {
                    it.weekIndex == week &&
                        it.kind == WorkoutKind.QUALITY
                }
            }

        assertEquals(2, sessionDays)
        assertTrue(sessions.any { it in 1 until sessionDays }, "sessions by week $sessions")
        assertTrue(sessions.contains(sessionDays), "sessions by week $sessions")
    }

    @Test
    fun `QA-24 a strides run's volume is its running, the walk backs counting no distance but their time`() {
        val walk = LeafStep(StepLabels.WALK_BACK, 60, null, null, PaceBand(700.0, 760.0), StepIntensity.REST)
        assertEquals(0.0, walk.volume(VolumeUnit.DISTANCE_M))
        assertEquals(60.0, walk.volume(VolumeUnit.TIME_SEC))

        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 20, weeks = 12, runsPerWeek = 5, raceDistanceM = TEN_K_M)
        val plan = PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)
        val strides = plan.workouts.filter { w -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }
        assertTrue(strides.isNotEmpty())
        for (w in strides) {
            val running = PlanFixtures.leaves(w).filterNot { it.hasLabel(StepLabels.WALK_BACK) }.sumOf { it.volume(VolumeUnit.DISTANCE_M) }
            assertEquals(running, w.volume, 1e-6, w.name)
        }
    }

    @Test
    fun `a low-volume Daniels run too short for strides beside the minimum keeps the run and drops the strides`() {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 7, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val hasStrides = { w: PlannedWorkout -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }
        val stridesDay =
            plan.workouts
                .filter(hasStrides)
                .map { it.date.toJavaLocalDate().dayOfWeek }
                .distinct()
                .single()
        val stridesRuns =
            (0 until spec.weeks - 1).mapNotNull { week ->
                plan.workouts.singleOrNull {
                    it.weekIndex == week &&
                        it.date.toJavaLocalDate().dayOfWeek == stridesDay
                }
            }

        // Week 1 keeps all 5 runs; its strides day is too short to give strides their share beside a mile (7 mi a week:
        // with walk backs no longer counted as running, QA-24, 8 mi a week now leaves room for them).
        val week1 = plan.workouts.filter { it.weekIndex == spec.weekIndex(1) }
        assertEquals(spec.runsPerWeek, week1.size, "$week1")
        val bare = week1.single { it.date.toJavaLocalDate().dayOfWeek == stridesDay }
        assertEquals(WorkoutKind.EASY, bare.kind)
        assertFalse(hasStrides(bare), "$bare")
        assertTrue(stridesRuns.any(hasStrides), "strides come back as volume grows: $stridesRuns")
    }

    @Test
    fun `race week trimmed by its budget keeps the easy days nearest the race, each at the method minimum`() {
        // 6 mi over 5 runs to a half in 6 weeks: race week's budget, half the low peak, holds some of its four easy days,
        // about a mile each. Held 4 weeks a level, as the builder holds a plan its 3-week holds would not help, the peak
        // stays low.
        val method = DanielsMethod()
        val request = PlanFixtures.requestAtMiles(method, 6, weeks = 6, runsPerWeek = 5, raceDistanceM = HALF_MARATHON_M)
        val spec =
            assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec.copy(buildHoldWeeks = ProgressionRule.BUILD_HOLD_WEEKS)
        val plan = PlanGenerator.generate(spec)
        val easy = plan.workouts.filter { it.weekIndex == spec.weeks - 1 && it.kind == WorkoutKind.EASY }
        val scheduled = desktopSchedule(spec).raceWeekEasyDays

        assertEquals(4, scheduled.size)
        assertTrue(easy.size in 1 until scheduled.size, "$easy")
        assertEquals(scheduled.takeLast(easy.size), easy.map { it.date.toJavaLocalDate().dayOfWeek }, "$easy")
        easy.forEach { assertTrue(it.volume >= method.easyRunMinimum - 1e-6, "$it") }
    }

    @ParameterizedTest(name = "{0} {1} mi")
    @MethodSource("rampBackCases")
    fun `a low-volume 5-run plan drops easy runs in its first weeks and has every run back by the peak`(
        id: MethodId,
        miles: Int,
    ) {
        val runs = 5
        val request = PlanFixtures.requestAtMiles(methodFor(id), miles, weeks = 16, runsPerWeek = runs, raceDistanceM = FIVE_K_M)
        val plan = PlanFixtures.generate(request)
        val counts = (0 until plan.spec.weeks).map { week -> plan.workouts.count { it.weekIndex == week } }

        assertTrue(counts.first() < runs, "week 1 runs $counts")
        assertTrue(counts.take(plan.spec.peakWeekIndex + 1).contains(runs), "every run back by the peak: $counts")
    }

    @Test
    fun `a Singles sharpener 2 days before a Monday race is kept and passes the taper window (AC 18)`() {
        val method = SinglesMethod()
        val request =
            PlanFixtures.request(
                method,
                runsPerWeek = 5,
                unavailableDays = setOf(DayOfWeek.THURSDAY, DayOfWeek.FRIDAY),
                raceDay = DayOfWeek.MONDAY,
                currentVolume = PlanFixtures.athleteVolume(method),
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val plan = PlanFixtures.planAt(request, PlanFixtures.GENEROUS_CEILING)
        val sharpener =
            plan.workouts.single {
                it.date.toJavaLocalDate() ==
                    assertIs<PlanGoal.Race>(plan.spec.goal).date.toJavaLocalDate().minusDays(2)
            }

        assertEquals(WorkoutKind.QUALITY, sharpener.kind, "Singles sharpener: $sharpener")
        plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.forEach {
            assertTrue(
                ChronoUnit.DAYS.between(it.date.toJavaLocalDate(), plan.spec.raceDate?.toJavaLocalDate()) >=
                    QUALITY_TAPER_DAYS.getValue(MethodId.SINGLES),
                "session $it",
            )
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("taperCases")
    fun `taper weeks and race week are shares of the actual peak (AC 55)`(case: TaperCase) {
        assertTaperShares(case.method, case.ceilingFactor, case.raceDistanceM, case.hours)
    }

    @Test
    fun `an easy-only Singles race week is at most 0_6 of the peak even when the ceiling sets the peak (AC 55)`() {
        assertTaperShares(SinglesMethod(), 1.0, MARATHON_M)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("taperShapeCases")
    fun `each method tapers each race distance over its own weeks, and an early-week race a week more`(case: TaperShapeCase) {
        val method = case.method
        val shape =
            method
                .taperShape(case.raceDistanceM, case.weeklyVolume)
                .forRaceOn(kotlinx.datetime.DayOfWeek.valueOf(case.raceDay.name), method.longRunMinDaysBeforeRace)

        assertEquals(case.shares, shape.weekShares)
        assertEquals(case.raceWeekShare, shape.raceWeekShare)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a ceiling above the safe-ramp peak changes no week of the plan (AC 54, 55)`(method: TrainingMethod) {
        val current = PlanFixtures.athleteVolume(method)
        val longest = PlanFixtures.athleteLongestRun(method)
        val unbounded = PlanFixtures.rampSpec(current, longest, runs = 5, ceiling = PlanFixtures.GENEROUS_CEILING, weeks = 12, method)
        val safeRampPeak = PlanGenerator.safeRampPeak(unbounded)
        val justAbove = unbounded.copy(volumeCeiling = safeRampPeak + 5 * ProgressionRule.volumeStep(method.volumeUnit))

        val volumes = { spec: PlanSpec ->
            val plan = PlanGenerator.generate(spec)
            (0 until spec.weeks).map { PlanFixtures.weekStepVolume(plan, it, method.volumeUnit) }
        }
        val expected = volumes(unbounded)
        assertTrue(expected.first() < safeRampPeak, "the plan ramps: $expected")
        assertEquals(expected, volumes(justAbove))
        expected.forEach { assertTrue(it <= safeRampPeak + 1e-6, "AC 54 $it above $safeRampPeak") }
    }

    /**
     * AC 55 on a 12-week, 5-run plan to a Saturday [raceDistanceM] race at [ceilingFactor] × the athlete's current volume,
     * [hours] a week when set: the peak before the taper weeks, each taper week but the last at its share of the peak and
     * the last, which the race's taper windows may cut, no more, and race week, its race counted, at its share: its runs
     * before the race what the race leaves of the share (a Daniels 5K or 10K exactly), or shakeouts when it leaves none;
     * a Copeland race week within its normal week less its cuts ([PlanFixtures.copelandBudget]).
     */
    private fun assertTaperShares(
        method: TrainingMethod,
        ceilingFactor: Double,
        raceDistanceM: Double,
        hours: Int? = null,
    ) {
        val current = hours?.let { it * SECONDS_PER_HOUR.toDouble() } ?: PlanFixtures.athleteVolume(method)
        val ceiling = minOf(ceilingFactor * current, PlanFixtures.GENEROUS_CEILING)
        val request =
            PlanFixtures.request(
                method,
                runsPerWeek = 5,
                raceDistanceM = raceDistanceM,
                ceiling = ceiling,
                currentVolume = current,
                recentLongestRun = PlanFixtures.athleteLongestRun(method),
            )
        val spec = PlanFixtures.spec(request)
        val plan = PlanGenerator.generate(spec)
        val taper = checkNotNull(spec.taper)
        val unit = method.volumeUnit
        val rounding = ProgressionRule.volumeStep(unit)
        val raceWeek = spec.weeks - 1
        val peakWeek = raceWeek - 1 - taper.weeks
        val peak = PlanFixtures.weekStepVolume(plan, peakWeek, unit)
        val raceWeekEasy =
            plan.workouts.filter { it.weekIndex == raceWeek && it.kind != WorkoutKind.RACE }.sumOf { PlanFixtures.stepVolume(it, unit) }

        assertEquals(spec.peakWeekIndex, peakWeek, "the peak before the taper weeks")
        assertEquals(minOf(ceiling, PlanGenerator.safeRampPeak(spec)), peak, rounding, "peak")
        taper.weekShares.forEachIndexed { i, share ->
            val week = PlanFixtures.weekStepVolume(plan, peakWeek + 1 + i, unit)
            if (peakWeek + 1 + i < raceWeek - 1) assertEquals(share * peak, week, rounding, "taper week ${i + 1}")
            assertTrue(week <= share * peak + rounding, "taper week ${i + 1} $week")
        }
        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        // Race week's share counts its race: its runs before the race, sessions included, take what the race leaves of it.
        // A Copeland race week takes its normal week less its cuts instead, the race not counted.
        val left = PlanFixtures.copelandBudget(plan) ?: (taper.raceWeekShare * peak - PlanFixtures.stepVolume(race, unit))
        if (method is DanielsMethod && raceDistanceM <= TEN_K_M) {
            assertEquals(left, raceWeekEasy, rounding, "race week")
        } else {
            assertTrue(raceWeekEasy <= maxOf(left, 0.0) + rounding || onlyShakeouts(plan, raceWeek), "race week $raceWeekEasy")
        }
    }

    /** Whether week [week]'s runs before its race are all shakeouts at the method minimum, as a race week its budget holds none of. */
    private fun onlyShakeouts(
        plan: GeneratedPlan,
        week: Int,
    ): Boolean {
        val method = plan.spec.method
        return plan.workouts
            .filter { it.weekIndex == week && it.kind != WorkoutKind.RACE }
            .all { it.kind == WorkoutKind.EASY && abs(PlanFixtures.stepVolume(it, method.volumeUnit) - method.easyRunMinimum) < 1e-6 }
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

        val belowMinimum = PlanFixtures.minimumCeiling(request) - ProgressionRule.volumeStep(spec.method.volumeUnit)

        assertThrows<IllegalArgumentException> {
            PlanGenerator.generate(
                spec.copy(
                    startDate =
                        spec.startDate
                            .toJavaLocalDate()
                            .plusWeeks(1)
                            .toKotlinLocalDate(),
                ),
            )
        }
        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(weeks = spec.weeks + 1)) }
        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(volumeCeiling = belowMinimum)) }
    }

    @Test
    fun `the safe-ramp peak of a plan too short for a build week is its current volume, without throwing`() {
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(PlanFixtures.request(DanielsMethod()))).spec
        // A marathon's race week and two taper weeks from a Monday, and the same weeks after a Tuesday lead-in: no build week.
        val race =
            PlanGoal.Race(
                spec.startDate
                    .toJavaLocalDate()
                    .plusDays(12)
                    .toKotlinLocalDate(),
                MARATHON_M,
            )
        val monday = spec.copy(goal = race, weeks = 3)
        val tuesday =
            monday.copy(
                startDate =
                    monday.startDate
                        .toJavaLocalDate()
                        .plusDays(1)
                        .toKotlinLocalDate(),
            )

        for (short in listOf(monday, tuesday)) {
            assertEquals(0, short.buildWeeks, "${short.startDate}")
            assertEquals(short.currentVolume, PlanGenerator.safeRampPeak(short), "${short.startDate}")
        }
    }

    @ParameterizedTest(name = "{0} race")
    @MethodSource("raceDays")
    fun `the last long run and session keep clear of an early-week race and race week stays below the week before (COR-2)`(
        raceDay: DayOfWeek,
    ) {
        for (method in listOf(DanielsMethod(), SinglesMethod())) {
            for (runs in 3..7) {
                val plan =
                    PlanFixtures.plan(
                        PlanFixtures.request(method, runsPerWeek = runs, raceDistanceM = MARATHON_M, raceDay = raceDay),
                        1.0,
                    )
                val raceDate = plan.spec.raceDate?.toJavaLocalDate()
                val lastLong = plan.workouts.last { it.kind == WorkoutKind.LONG }
                val lastSession = plan.workouts.last { it.kind == WorkoutKind.QUALITY }

                assertTrue(
                    ChronoUnit.DAYS.between(lastLong.date.toJavaLocalDate(), raceDate) >= LONG_RUN_TAPER_DAYS,
                    "${method.id} runs=$runs $lastLong",
                )
                assertTrue(
                    ChronoUnit.DAYS.between(lastSession.date.toJavaLocalDate(), raceDate) >= QUALITY_TAPER_DAYS.getValue(method.id),
                    "${method.id} runs=$runs $lastSession",
                )
                val raceWeek = plan.spec.weeks - 1
                if (method.id == MethodId.DANIELS) {
                    // Race week is judged by its training, the race left out.
                    val training = plan.weekVolume(raceWeek) - plan.workouts.single { it.kind == WorkoutKind.RACE }.volume
                    assertTrue(training < plan.weekVolume(raceWeek - 1), "${method.id} runs=$runs AC 69 race week")
                }
            }
        }
    }

    companion object {
        // Days the last long run keeps clear of the race (COR-2).
        private const val LONG_RUN_TAPER_DAYS = 6L

        // Days a quality session keeps clear of the race: Singles keeps a sharpener 2 days out (SPEC AC 18).
        private val QUALITY_TAPER_DAYS = mapOf(MethodId.DANIELS to 4L, MethodId.SINGLES to 2L)

        // Race-week easy running as a share of the peak (SPEC AC 55).
        private const val DANIELS_RACE_WEEK_SHARE = 0.5
        private const val SINGLES_RACE_WEEK_SHARE = 0.6

        // Every race distance the grid plans for: each tapers its own way.
        private val RACE_DISTANCES = listOf(FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M)

        // Ceilings as factors of current volume: at it, well above it, and effectively none (AC 54).
        private val CEILING_FACTORS = listOf(1.0, 3.0, 1e6)
        private val AWAY_CEILING_FACTORS = listOf(1.0, 1e6)

        private val OFF_DAYS = listOf(emptySet(), setOf(DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY))
        private val LONG_RUN_DAYS = listOf(DayOfWeek.SUNDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY)

        // Saturday is unavailable in the second day set, so a Saturday race lands on an unavailable weekday (AC 57).
        private val RACE_DAYS = listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.TUESDAY)

        private fun days(
            first: LocalDate,
            count: Long,
        ) = first..first.plusDays(count - 1)

        /**
         * The away axis's stretches (SPEC AC 195), as date ranges for a plan whose first week after the peak, a taper week
         * or race week, has the given index from a Monday start, and its race date.
         */
        private val AWAY_STRETCHES: Map<String, (Int, LocalDate) -> List<ClosedRange<LocalDate>>> =
            mapOf(
                "none" to { _, _ -> emptyList() },
                "2 days" to { _, _ -> listOf(days(day(3, DayOfWeek.TUESDAY), 2)) },
                "3 days on the long-run day" to { _, _ -> listOf(days(day(3, DayOfWeek.FRIDAY), 3)) },
                "7-day build week" to { _, _ -> listOf(days(day(4, DayOfWeek.MONDAY), 7)) },
                "back-to-back 3 + 4 days" to
                    { _, _ -> listOf(days(day(3, DayOfWeek.WEDNESDAY), 3), days(day(3, DayOfWeek.SATURDAY), 4)) },
                "3 days in the first taper week" to { firstTaperWeek, _ -> listOf(days(day(firstTaperWeek, DayOfWeek.TUESDAY), 3)) },
                "7 days ending 3 days before race day" to { _, race -> listOf(race.minusDays(9)..race.minusDays(3)) },
                "the lead-in's long-run day" to { _, _ -> listOf(days(day(0, DayOfWeek.SUNDAY), 1)) },
                "35 days" to { _, _ -> listOf(days(day(2, DayOfWeek.MONDAY), 35)) },
                // A marathon's recovery runs to the Sunday of week 4: these stretches' return windows lie inside it.
                "7 days in recovery week 2" to { _, _ -> listOf(days(day(1, DayOfWeek.MONDAY), 7)) },
                "12 days ending in recovery week 3" to { _, _ -> listOf(days(day(1, DayOfWeek.WEDNESDAY), 12)) },
            )

        /** The away stretches plans without a race are checked around (SPEC AC 49), and their Base length. */
        private val NON_RACE_STRETCHES = listOf("3 days on the long-run day", "7-day build week", "35 days")

        /**
         * A Post-race plan's stretches: the non-race ones, and two whose return windows (halves after 7 and 12 days) cap
         * recovery runs inside the plan (SPEC AC 33, 49).
         */
        private val RECOVERY_STRETCHES = listOf("7 days in recovery week 2", "12 days ending in recovery week 3")
        private val POST_RACE_STRETCHES = NON_RACE_STRETCHES + RECOVERY_STRETCHES
        private const val NON_RACE_WEEKS = 12

        // A Maintenance plan's full weeks (SPEC AC 118).
        private const val MAINTENANCE_WEEKS = 16

        // A cap the Thursday limited weekday and the peak week's limited days take (SPEC AC 197).
        private const val THIRTY_MINUTES_SEC = 1800
        private const val FORTY_FIVE_MINUTES_SEC = 2700

        /** The limited axis's limits (SPEC AC 197): dated limited days and limited weekdays for a plan peaking in the given week. */
        private val LIMITS: Map<String, (Int) -> Pair<PlanAvailability, Map<DayOfWeek, Int?>>> =
            mapOf(
                "no limited days" to { _ -> PlanAvailability.NONE to emptyMap() },
                "Thursday limited to 30 min" to { _ -> PlanAvailability.NONE to mapOf(DayOfWeek.THURSDAY to THIRTY_MINUTES_SEC) },
                "Thursday limited with no cap" to { _ -> PlanAvailability.NONE to mapOf(DayOfWeek.THURSDAY to null) },
                "the peak week limited to 45 min" to { peak ->
                    PlanFixtures.away(
                        days(day(peak, DayOfWeek.MONDAY), 7),
                        availability = Availability.LIMITED,
                        capSec = FORTY_FIVE_MINUTES_SEC,
                    ) to
                        emptyMap()
                },
            )

        @JvmStatic
        fun raceDays(): List<DayOfWeek> = DayOfWeek.entries

        /** 5 to 9 mi a week over 3 to 5 runs, to every race from a 5K to a marathon, in a 16-week plan. */
        @JvmStatic
        fun lowVolumeCases(): List<LowVolumeCase> =
            PlanFixtures.methods().flatMap { method ->
                (5..9).flatMap { miles ->
                    (3..5).flatMap { runs ->
                        listOf(FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M).map { LowVolumeCase(method, miles, runs, it, 16) }
                    }
                }
            }

        /**
         * The down-week axis (SPEC AC 194): every interval and Off, both methods, 3, 5 and 7 runs, 9 to 30 weeks, a 10K
         * and a marathon; the ceiling rotates across the cases, so guard-bound and ceiling-bound ramps are both covered.
         */
        @JvmStatic
        fun downWeekGrid(): List<DownWeekCase> {
            var index = 0
            return PlanFixtures.methods().flatMap { method ->
                listOf(3, 4, 5, null).flatMap { every ->
                    listOf(3, 5, 7).flatMap { runs ->
                        listOf(9, 12, 18, 30).flatMap { weeks ->
                            listOf(TEN_K_M, MARATHON_M).map { race ->
                                DownWeekCase(method, every, runs, weeks, race, CEILING_FACTORS[index++ % CEILING_FACTORS.size])
                            }
                        }
                    }
                }
            }
        }

        /**
         * The away axis (SPEC AC 195), and a 12-week Base, a Maintenance and a marathon's Post-race plan around a 3-day,
         * a 7-day and a 35-day stretch (AC 49); the ceiling alternates between the athlete's volume and none, and the
         * 18-week race plans and the Base plans have down weeks.
         */
        @JvmStatic
        fun awayGrid(): List<AwayCase> {
            var index = 0
            val race =
                PlanFixtures.methods().flatMap { method ->
                    listOf(3, 5).flatMap { runs ->
                        listOf(12, 18).flatMap { weeks ->
                            (AWAY_STRETCHES.keys - RECOVERY_STRETCHES.toSet()).map {
                                // The 18-week plans take the method's down weeks, so a down week falls before, in and
                                // after the stretches (AC 35, 96).
                                AwayCase(
                                    method,
                                    runs,
                                    weeks,
                                    it,
                                    AWAY_CEILING_FACTORS[index++ % AWAY_CEILING_FACTORS.size],
                                    downWeeks = weeks == 18,
                                )
                            }
                        }
                    }
                }
            val nonRace =
                PlanFixtures.methods().flatMap { method ->
                    listOf(3, 5).flatMap { runs ->
                        listOf(PlanType.BASE, PlanType.MAINTENANCE, PlanType.POST_RACE).flatMap { type ->
                            (if (type == PlanType.POST_RACE) POST_RACE_STRETCHES else NON_RACE_STRETCHES).map {
                                AwayCase(
                                    method,
                                    runs,
                                    NON_RACE_WEEKS,
                                    it,
                                    AWAY_CEILING_FACTORS[index++ % AWAY_CEILING_FACTORS.size],
                                    type,
                                    downWeeks = type == PlanType.BASE,
                                )
                            }
                        }
                    }
                }
            return race + nonRace
        }

        /**
         * The plan-type axis (SPEC AC 196): Base of 6, 10 and 30 weeks, Maintenance, and Post-race after each standard
         * distance, for both methods at 3, 5 and 7 runs.
         */
        @JvmStatic
        fun planTypeGrid(): List<PlanTypeCase> =
            PlanFixtures.methods().flatMap { method ->
                listOf(3, 5, 7).flatMap { runs ->
                    listOf(6, 10, 30).map { PlanTypeCase(method, runs, PlanType.BASE, baseWeeks = it) } +
                        PlanTypeCase(method, runs, PlanType.MAINTENANCE) +
                        PostRaceChecks.RECOVERY_DAYS.keys.map { PlanTypeCase(method, runs, PlanType.POST_RACE, raceDistanceM = it) }
                }
            }

        /** The limited axis (SPEC AC 197). */
        @JvmStatic
        fun limitedGrid(): List<LimitedCase> =
            PlanFixtures.methods().flatMap { method ->
                listOf(3, 5).flatMap { runs ->
                    listOf(12, 18).flatMap { weeks -> LIMITS.keys.map { LimitedCase(method, runs, weeks, it) } }
                }
            }

        /** Singles' sessions hold a 5 mi week to fewer runs through the peak, so its case is at 8 mi. */
        @JvmStatic
        fun rampBackCases(): List<Arguments> = listOf(Arguments.of(MethodId.DANIELS, 5), Arguments.of(MethodId.SINGLES, 8))

        /**
         * Every race distance with the ceiling setting the peak (1×) and the safe-ramp peak setting it (unbounded); Singles
         * 1× is disabled. A Singles marathon also at 10 h a week, where it tapers a week before race week.
         */
        @JvmStatic
        fun taperCases(): List<TaperCase> =
            RACE_DISTANCES.flatMap { listOf(TaperCase(DanielsMethod(), 1.0, it), TaperCase(DanielsMethod(), 1e6, it)) } +
                RACE_DISTANCES.map { TaperCase(SinglesMethod(), 1e6, it) } +
                TaperCase(SinglesMethod(), 1e6, MARATHON_M, hours = 10)

        /**
         * The taper of each method and race distance (docs/DOMAIN.md "Taper by race distance"): Daniels' by distance, a 10K
         * or shorter in race week; Singles' in race week but for a marathon tapering from 8 h a week or more; a race before
         * Saturday adds the week its taper windows reach back into to a taper in race week alone.
         */
        @JvmStatic
        fun taperShapeCases(): List<TaperShapeCase> {
            val daniels = DanielsMethod()
            val singles = SinglesMethod()
            val miles = PlanFixtures.athleteVolume(daniels)
            val hours = { h: Double -> h * SECONDS_PER_HOUR }
            val saturday = DayOfWeek.SATURDAY
            return listOf(
                TaperShapeCase(daniels, METERS_PER_MILE, miles, saturday, emptyList(), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, FIVE_K_M, miles, saturday, emptyList(), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, FIVE_K_M, miles, DayOfWeek.SUNDAY, emptyList(), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, FIVE_K_M, miles, DayOfWeek.FRIDAY, listOf(1.0), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, FIVE_K_M, miles, DayOfWeek.MONDAY, listOf(1.0), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, TEN_K_M, miles, saturday, emptyList(), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, TEN_K_M, miles, DayOfWeek.MONDAY, listOf(1.0), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, FIFTEEN_K_M, miles, saturday, listOf(0.7), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, HALF_MARATHON_M, miles, saturday, listOf(0.7), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(daniels, MARATHON_M, miles, saturday, listOf(0.88, 0.76), DANIELS_RACE_WEEK_SHARE),
                TaperShapeCase(singles, FIVE_K_M, hours(7.0), saturday, emptyList(), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, TEN_K_M, hours(7.0), DayOfWeek.SUNDAY, emptyList(), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, HALF_MARATHON_M, hours(12.0), saturday, emptyList(), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, HALF_MARATHON_M, hours(7.0), DayOfWeek.TUESDAY, listOf(1.0), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, MARATHON_M, hours(4.0), saturday, emptyList(), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, MARATHON_M, hours(6.0), saturday, emptyList(), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, MARATHON_M, hours(7.9), saturday, emptyList(), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, MARATHON_M, hours(8.0), saturday, listOf(0.7), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, MARATHON_M, hours(10.0), saturday, listOf(0.7), SINGLES_RACE_WEEK_SHARE),
                TaperShapeCase(singles, MARATHON_M, hours(14.0), DayOfWeek.MONDAY, listOf(0.7), SINGLES_RACE_WEEK_SHARE),
            )
        }

        /** The full product over the other axes; long-run and race weekdays rotate across it by case index. */
        @JvmStatic
        fun grid(): List<Case> {
            var index = 0
            return listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                OFF_DAYS.flatMap { off ->
                    (3..7).filter { it <= DayOfWeek.entries.size - off.size }.flatMap { runs ->
                        listOf(6, 7, 12, 18, 30).flatMap { weeks ->
                            RACE_DISTANCES.flatMap { race ->
                                CEILING_FACTORS.map { ceiling ->
                                    val i = index++
                                    val longRunDay = (LONG_RUN_DAYS - off).let { it[i % it.size] }
                                    Case(method, runs, weeks, off, longRunDay, RACE_DAYS[i / 3 % RACE_DAYS.size], race, ceiling)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** The largest one-week rise from [previous]: the level [ProgressionRule.allowedAfter] gives once its hold is done. */
    private fun maxRise(
        previous: Double,
        established: Double?,
        runsPerWeek: Int,
        step: Double,
    ): Double = ProgressionRule.allowedAfter(previous, Int.MAX_VALUE, established, runsPerWeek, step) - previous

    private fun explicitDownWeekInterval(method: TrainingMethod): Int = if (method.id == MethodId.DANIELS) 3 else 4
}
