package com.runningcoach.domain

import com.runningcoach.testing.AwayChecks
import com.runningcoach.testing.DownWeekChecks
import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.floor
import kotlin.math.round
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Plan-shape properties over a grid of methods, run counts, lengths, unavailable days, long-run and race weekdays,
 * races and ceilings. Volumes are summed from each workout's steps, never read from the generator's own figures.
 */
class PlanGeneratorPropertiesTest {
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

    /** [stretch] names one of [AWAY_STRETCHES]; [ceiling] is a factor of the athlete's current weekly volume. */
    data class AwayCase(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val stretch: String,
        val ceiling: Double,
    ) {
        override fun toString() = "${method.id} runs=$runsPerWeek weeks=$weeks $stretch ceiling ×$ceiling"
    }

    /** [limits] names one of [LIMITS]; plans use the method's default down weeks. */
    data class LimitedCase(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val limits: String,
    ) {
        override fun toString() = "${method.id} runs=$runsPerWeek weeks=$weeks $limits"
    }

    data class TaperCase(
        val method: TrainingMethod,
        val ceilingFactor: Double,
    ) {
        override fun toString() = "${method.id} ceiling ×$ceilingFactor"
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
        val current = checkNotNull(request.currentVolume)
        val base = PlanFixtures.planAt(request, minOf(case.ceiling * current, PlanFixtures.GENEROUS_CEILING)).spec
        // A start after the base's Monday has the race date and full weeks of the plan started the next Monday.
        val nextMonday = PlanGenerator.generate(base.copy(startDate = base.startDate.plusWeeks(1), weeks = base.weeks - 1))

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                val off = PlanGenerator.generate(spec.copy(downWeekEvery = null))
                assertPlanShape(case, plan, current, off)
                assertPlanShape(case, off, current)
                DownWeekChecks.assertDownWeeks(plan, off)
                if (spec.startDate != base.startDate) {
                    assertEquals(taperAndRaceWeeks(nextMonday), taperAndRaceWeeks(plan), "AC 135 taper and race weeks")
                }
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.dayOfWeek}: ${e.message}", e)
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
                throw AssertionError("start ${spec.startDate.dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("awayGrid")
    fun `away stretches keep every away and return rule on every start weekday, with no check finding or FAIL (AC 195)`(case: AwayCase) {
        val current = PlanFixtures.athleteVolume(case.method)
        val plain =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                currentVolume = current,
                recentLongestRun = PlanFixtures.athleteLongestRun(case.method),
                ceiling = minOf(case.ceiling * current, PlanFixtures.GENEROUS_CEILING),
            )
        val stretches = AWAY_STRETCHES.getValue(case.stretch)(case.weeks, checkNotNull(plain.raceDate))
        val request = plain.copy(availability = PlanFixtures.away(*stretches.toTypedArray()))
        val base = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request), "AC 48").spec

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                AwayChecks.assertAwayPlan(
                    PlanGenerator.generate(spec),
                    PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)),
                )
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.dayOfWeek}: ${e.message}", e)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("limitedGrid")
    fun `limited days and weekdays keep every limited-day rule on every start weekday, with no check finding or FAIL (AC 197)`(
        case: LimitedCase,
    ) {
        val (availability, limitedWeekdays) = LIMITS.getValue(case.limits)(case.weeks)
        val request =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                currentVolume = PlanFixtures.athleteVolume(case.method),
                recentLongestRun = PlanFixtures.athleteLongestRun(case.method),
                ceiling = PlanFixtures.athleteVolume(case.method),
                downWeekEvery = case.method.defaultDownWeekEvery,
                availability = availability,
                limitedWeekdays = limitedWeekdays,
            )
        val base = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        PlanFixtures.forEachStartWeekday(base) { spec ->
            try {
                val plan = PlanGenerator.generate(spec)
                // A limited weekday is part of the run pattern, not a limited day (SPEC AC 233), so it stays in the plan
                // the dated limited days are measured against.
                AwayChecks.assertAwayPlan(plan, PlanGenerator.generate(spec.copy(availability = PlanAvailability.NONE)))
                if (limitedWeekdays.isNotEmpty()) {
                    val downWeeks = { p: GeneratedPlan -> p.weeks.filter { it.downWeek }.map { it.index } }
                    val noLimitedWeekday = PlanGenerator.generate(spec.copy(limitedWeekdays = emptyMap()))
                    assertEquals(downWeeks(noLimitedWeekday), downWeeks(plan), "AC 197 down weeks with a limited weekday")
                }
            } catch (e: AssertionError) {
                throw AssertionError("start ${spec.startDate.dayOfWeek}: ${e.message}", e)
            }
        }
    }

    /** Every [WorkoutKind], date and volume in [plan]'s taper weeks and race week. */
    private fun taperAndRaceWeeks(plan: GeneratedPlan): List<Triple<WorkoutKind, LocalDate, Double>> {
        val weeks = plan.weeks.filter { it.phase == PlanPhaseName.TAPER }.map { it.index }
        return plan.workouts.filter { it.weekIndex in weeks }.map { Triple(it.kind, it.date, it.volume) }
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
        val folder = spec.folderStart
        val lead = leadInWeeks(spec)

        assertEquals(DayOfWeek.MONDAY, folder.dayOfWeek, "AC 129 folder start")
        assertTrue(!folder.isAfter(spec.startDate) && folder.plusWeeks(1).isAfter(spec.startDate), "AC 129 $folder for ${spec.startDate}")
        plan.workouts.forEach { assertTrue(!it.date.isBefore(spec.startDate), "AC 131 before the start: $it") }
        plan.workouts.forEach { assertEquals(ChronoUnit.DAYS.between(folder, it.date).toInt(), it.day, "AC 131 day offset of $it") }
        assertEquals(plan.workouts.sortedBy { it.day }, plan.workouts, "workouts in day order")
        plan.workouts.forEach { assertEquals(PlanFixtures.stepVolume(it, unit), it.volume, 1e-6, "reported volume of $it") }

        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        assertEquals(spec.raceDate, race.date, "AC 56 race date")
        assertEquals(raceWeek, race.weekIndex, "race in the week after the last training week")

        nonRace.forEach { assertTrue(it.date.dayOfWeek !in case.unavailableDays, "AC 57 ${it.date.dayOfWeek} unavailable: $it") }

        // Full week 1's run days are the schedule's; the lead-in runs on those from the start date on (AC 132).
        val runDays = plan.workouts.filter { it.weekIndex == lead }.map { it.date.dayOfWeek }
        assertEquals(case.runsPerWeek, runDays.size, "AC 58 runs in full week 1")
        val started = { week: Int, day: DayOfWeek ->
            !folder.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day)).isBefore(spec.startDate)
        }
        for (week in 0 until raceWeek) {
            val workouts = plan.workouts.filter { it.weekIndex == week }
            assertEquals(runDays.filter { started(week, it) }, workouts.map { it.date.dayOfWeek }, "AC 58, 132 run days in week $week")
            val longDate = folder.plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(case.longRunDay))
            val longExpected = ChronoUnit.DAYS.between(longDate, spec.raceDate) >= LONG_RUN_TAPER_DAYS && started(week, case.longRunDay)
            assertEquals(if (longExpected) 1 else 0, workouts.count { it.kind == WorkoutKind.LONG }, "AC 134 long runs in week $week")
        }
        plan.workouts.filter { it.kind == WorkoutKind.LONG }.forEach { assertEquals(case.longRunDay, it.date.dayOfWeek, "AC 59 $it") }

        // AC 18: the taper keeps the long run and quality sessions clear of the days before the race.
        for (workout in nonRace) {
            val daysBefore = ChronoUnit.DAYS.between(workout.date, spec.raceDate)
            if (workout.kind == WorkoutKind.LONG) assertTrue(daysBefore >= LONG_RUN_TAPER_DAYS, "long run $daysBefore days before the race")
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
        val raceBand = method.raceBand(spec.anchorVdot, spec.raceDistanceM)
        assertEquals(listOf(raceBand), PlanFixtures.leaves(race).map { it.pace }, "the race is paced at the predicted race pace")
        val leaves = plan.workouts.flatMap(PlanFixtures::leaves)
        leaves.forEach { assertTrue(it.pace in bands.all() + raceBand, "AC 75 off-method pace on $it") }

        leaves.forEach { leaf ->
            assertEquals(leaf.intensity == StepIntensity.REST, leaf.pace == bands.rest, "AC 141 rest band iff rest intensity: $leaf")
            if (leaf.intensity == StepIntensity.REST) {
                assertTrue(leaf.hasLabel(StepLabels.JOG) || leaf.hasLabel(StepLabels.WALK_BACK), "AC 141 recovery label: $leaf")
            }
            if (leaf.hasLabel(StepLabels.JOG) || leaf.hasLabel(StepLabels.WALK_BACK)) {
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
    private fun leadInWeeks(spec: PlanSpec): Int = if (spec.startDate.dayOfWeek == DayOfWeek.MONDAY) 0 else 1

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
                spec.recentLongestRun,
                current,
                spec.runsPerWeek,
                spec.currentVolumeEdited,
                rounding,
                spec.method.easyRunMinimum,
            )
        val lead = leadInWeeks(spec)
        val firstWeekGuard = round(current / rounding) * rounding + step

        val week1 = minOf(current, spec.volumeCeiling, spec.runsPerWeek * ProgressionRule.perRunLimit(baseline, 0.0, step))
        assertEquals(week1, volumes[lead], rounding, "AC 44 week 1")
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
                assertEquals(week1 * share, volumes[0], rounding, "AC 133 lead-in of $leadInRuns runs")
                assertTrue(volumes[0] <= firstWeekGuard * share + 1e-6, "AC 45 lead-in ${volumes[0]}")
                listOf(if (leadInRuns == 0) current else volumes[0] / share) + training.drop(1)
            }
        // A down week is no step on the ramp (SPEC AC 180): the week after it rises from the week before it.
        rises.withIndex().filterNot { plan.weeks[it.index].downWeek }.zipWithNext().forEach { (previous, next) ->
            val allowed = ProgressionRule.maxRise(previous.value, spec.establishedVolume, spec.runsPerWeek, step)
            assertTrue(
                next.value - previous.value <= allowed + rounding,
                "AC 46 rise into week ${next.index}: ${previous.value} to ${next.value}",
            )
        }

        val peak = lead + spec.buildWeeks - 1
        val levels = ProgressionRule.levels(current, spec.establishedVolume, spec.runsPerWeek, step, spec.buildWeeks)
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
                val rule = minOf(spec.volumeCeiling, levels[week - lead], spec.runsPerWeek * limit)
                val target = if (week < peak) minOf(rule, volumes[peak]) else rule
                assertEquals(target, volumes[week], rounding, "AC 144 week ${week - lead + 1}")
                // A week of enough runs to be held to the share is never split evenly: its long run starts at
                // LONG_RUN_SHARE of the week, unless the per-run guard caps it.
                val long = plan.workouts.singleOrNull { it.weekIndex == week && it.kind == WorkoutKind.LONG }
                if (long != null) {
                    val start = minOf(LONG_RUN_SHARE * volumes[week], limit) - ProgressionRule.roundingUnit(unit)
                    assertTrue(PlanFixtures.stepVolume(long, unit) >= start - 1e-6, "week $week long run ${long.volume} under $start")
                }
            }
        }

        val safeRampPeak = PlanGenerator.safeRampPeak(spec)
        (0 until raceWeek).forEach { assertTrue(volumes[it] <= volumes[peak] + 1e-6, "AC 53 week $it ${volumes[it]} above the peak") }
        (peak + 1 until raceWeek).forEach { assertTrue(volumes[it] < volumes[it - 1], "AC 53 week $it not below week ${it - 1}") }
        assertEquals(minOf(spec.volumeCeiling, safeRampPeak), volumes[peak], rounding, "AC 51 peak")
        if (spec.volumeCeiling > safeRampPeak) volumes.forEach { assertTrue(it <= safeRampPeak + 1e-6, "AC 54 $it above $safeRampPeak") }

        assertEquals(TAPER_SHARES[0] * volumes[peak], volumes[peak + 1], rounding, "AC 55 week F-2")
        assertTrue(volumes[peak + 2] <= TAPER_SHARES[1] * volumes[peak] + rounding, "AC 55 week F-1 ${volumes[peak + 2]}")
        val raceWeekShare = if (spec.method.id == MethodId.DANIELS) DANIELS_RACE_WEEK_SHARE else SINGLES_RACE_WEEK_SHARE
        val raceWeekEasy =
            plan.workouts
                .filter {
                    it.weekIndex == raceWeek && it.kind != WorkoutKind.RACE
                }.sumOf { PlanFixtures.stepVolume(it, unit) }
        assertTrue(raceWeekEasy <= raceWeekShare * volumes[peak] + rounding, "AC 55 race week $raceWeekEasy")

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
        assertEquals(spec.currentVolume, week1, tolerance, "week 1")
        if (spec.leadInWeeks == 1) {
            // AC 133 by the runs the lead-in keeps, as rule 1 prorates it.
            val runs = plan.workouts.count { it.weekIndex == 0 }
            val leadIn = PlanFixtures.weekStepVolume(plan, 0, unit)
            assertTrue(leadIn <= spec.currentVolume * runs / spec.runsPerWeek + tolerance, "lead-in $leadIn over $runs runs")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a Saturday-start lead-in keeps its one long run when a run's share of week 1 reaches the minimum (RR-1)`(method: TrainingMethod) {
        // 5 mi over 5 runs from a Saturday: the lead-in has only Sunday's long run. Its share of 5 mi is a mile, the
        // Daniels minimum, so it keeps it; Singles' 50 min share 10 min a run, under its 20 min minimum, so keeps none.
        val request = PlanFixtures.requestAtMiles(method, 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M, DayOfWeek.SATURDAY)
        val plan = PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)
        val leadIn = plan.workouts.filter { it.weekIndex == 0 }

        assertEquals(1, plan.spec.leadInWeeks)
        when (method.id) {
            MethodId.DANIELS -> {
                val run = leadIn.single()
                assertEquals(WorkoutKind.LONG to DayOfWeek.SUNDAY, run.kind to run.date.dayOfWeek)
                assertEquals(METERS_PER_MILE, PlanFixtures.stepVolume(run, method.volumeUnit), 1e-6)
            }
            MethodId.SINGLES -> assertEquals(emptyList(), leadIn)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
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
                if (count == 1) assertEquals(WorkoutKind.LONG to DayOfWeek.SUNDAY, leadIn.single().kind to leadIn.single().date.dayOfWeek)
            }
        }
    }

    @Test
    fun `a lead-in of one run when the long-run day has not started takes the earliest started run day (RR-1)`() {
        // Long run on Wednesday, start Friday: Saturday is the only run day left, and a mile fits on it as an easy run.
        val request =
            PlanFixtures
                .requestAtMiles(DanielsMethod(), 5, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M, DayOfWeek.FRIDAY)
                .copy(longRunDay = DayOfWeek.WEDNESDAY)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val leadIn = plan.workouts.filter { it.weekIndex == 0 }

        assertEquals(listOf(DayOfWeek.SATURDAY), schedule(spec).runDays.filter { it >= DayOfWeek.FRIDAY })
        assertEquals(listOf(WorkoutKind.EASY to DayOfWeek.SATURDAY), leadIn.map { it.kind to it.date.dayOfWeek })
        assertEquals(METERS_PER_MILE, PlanFixtures.stepVolume(leadIn.single(), spec.method.volumeUnit), 1e-6)
    }

    @Test
    fun `a low-volume lead-in is empty only when a run's share of week 1 is under the method minimum (RR-1)`() {
        for (method in methods()) {
            val unit = ProgressionRule.roundingUnit(method.volumeUnit)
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
                .copy(recentLongestRun = minutes * minute)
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
        val plan = PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)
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
        val sessionDays = schedule(spec).qualityDays.size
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
    fun `a low-volume Daniels run too short for strides beside the minimum keeps the run and drops the strides`() {
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), 8, weeks = 12, runsPerWeek = 5, raceDistanceM = FIVE_K_M)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val hasStrides = { w: PlannedWorkout -> PlanFixtures.leaves(w).any { it.hasLabel(StepLabels.STRIDES) } }
        val stridesDay =
            plan.workouts
                .filter(hasStrides)
                .map { it.date.dayOfWeek }
                .distinct()
                .single()
        val stridesRuns =
            (0 until spec.weeks - 1).mapNotNull { week ->
                plan.workouts.singleOrNull {
                    it.weekIndex == week &&
                        it.date.dayOfWeek == stridesDay
                }
            }

        // Week 1 keeps all 5 runs; its strides day runs 1.4 mi, too short to give strides their share beside a mile.
        val week1 = plan.workouts.filter { it.weekIndex == spec.weekIndex(1) }
        assertEquals(spec.runsPerWeek, week1.size, "$week1")
        val bare = week1.single { it.date.dayOfWeek == stridesDay }
        assertEquals(WorkoutKind.EASY, bare.kind)
        assertFalse(hasStrides(bare), "$bare")
        assertTrue(stridesRuns.any(hasStrides), "strides come back as volume grows: $stridesRuns")
    }

    @Test
    fun `race week trimmed by its budget keeps the easy days nearest the race, each at the method minimum`() {
        // 6 mi over 5 runs to a half: race week's budget gives two of its four easy days a mile each.
        val method = DanielsMethod()
        val request = PlanFixtures.requestAtMiles(method, 6, weeks = 16, runsPerWeek = 5, raceDistanceM = HALF_MARATHON_M)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec
        val plan = PlanGenerator.generate(spec)
        val easy = plan.workouts.filter { it.weekIndex == spec.weeks - 1 && it.kind == WorkoutKind.EASY }
        val scheduled = schedule(spec).raceWeekEasyDays

        assertEquals(4, scheduled.size)
        assertEquals(scheduled.takeLast(2), easy.map { it.date.dayOfWeek }, "$easy")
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
        val plan = PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)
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
        val sharpener = plan.workouts.single { it.date == checkNotNull(plan.spec.raceDate).minusDays(2) }

        assertEquals(WorkoutKind.QUALITY, sharpener.kind, "Singles sharpener: $sharpener")
        plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.forEach {
            assertTrue(ChronoUnit.DAYS.between(it.date, plan.spec.raceDate) >= QUALITY_TAPER_DAYS.getValue(MethodId.SINGLES), "session $it")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("taperCases")
    fun `taper weeks and race week are shares of the actual peak (AC 55)`(case: TaperCase) {
        assertTaperShares(case.method, case.ceilingFactor)
    }

    @Test
    fun `Singles race week is 0_6 of the peak even when the ceiling sets the peak (AC 55)`() {
        assertTaperShares(SinglesMethod(), 1.0)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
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

    /** AC 55 on a 12-week, 5-run plan at [ceilingFactor] × the athlete's current volume. */
    private fun assertTaperShares(
        method: TrainingMethod,
        ceilingFactor: Double,
    ) {
        val current = PlanFixtures.athleteVolume(method)
        val ceiling = minOf(ceilingFactor * current, PlanFixtures.GENEROUS_CEILING)
        val spec = PlanFixtures.rampSpec(current, PlanFixtures.athleteLongestRun(method), runs = 5, ceiling = ceiling, weeks = 12, method)
        val plan = PlanGenerator.generate(spec)
        val unit = method.volumeUnit
        val rounding = ProgressionRule.volumeStep(unit)
        val raceWeek = spec.weeks - 1
        val peak = PlanFixtures.weekStepVolume(plan, raceWeek - 3, unit)
        val raceWeekEasy =
            plan.workouts.filter { it.weekIndex == raceWeek && it.kind != WorkoutKind.RACE }.sumOf { PlanFixtures.stepVolume(it, unit) }
        val raceWeekShare = if (method.id == MethodId.DANIELS) DANIELS_RACE_WEEK_SHARE else SINGLES_RACE_WEEK_SHARE

        assertEquals(minOf(ceiling, PlanGenerator.safeRampPeak(spec)), peak, rounding, "peak")
        assertEquals(0.88 * peak, PlanFixtures.weekStepVolume(plan, raceWeek - 2, unit), rounding, "week F-2")
        assertEquals(0.76 * peak, PlanFixtures.weekStepVolume(plan, raceWeek - 1, unit), rounding, "week F-1")
        assertEquals(raceWeekShare * peak, raceWeekEasy, rounding, "race week")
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

        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(startDate = spec.startDate.plusWeeks(1))) }
        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(weeks = spec.weeks + 1)) }
        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(volumeCeiling = belowMinimum)) }
    }

    @Test
    fun `the safe-ramp peak of a plan too short for a build week is its current volume, without throwing`() {
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(PlanFixtures.request(DanielsMethod()))).spec
        // Race week and the two taper weeks from a Monday, and the same weeks after a Tuesday lead-in: no build week.
        val monday = spec.copy(raceDate = spec.startDate.plusDays(12), weeks = 3)
        val tuesday = monday.copy(startDate = monday.startDate.plusDays(1))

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
                val raceDate = plan.spec.raceDate
                val lastLong = plan.workouts.last { it.kind == WorkoutKind.LONG }
                val lastSession = plan.workouts.last { it.kind == WorkoutKind.QUALITY }

                assertTrue(ChronoUnit.DAYS.between(lastLong.date, raceDate) >= LONG_RUN_TAPER_DAYS, "${method.id} runs=$runs $lastLong")
                assertTrue(
                    ChronoUnit.DAYS.between(lastSession.date, raceDate) >= QUALITY_TAPER_DAYS.getValue(method.id),
                    "${method.id} runs=$runs $lastSession",
                )
                val raceWeek = plan.spec.weeks - 1
                if (method.id == MethodId.DANIELS) {
                    assertTrue(plan.weekVolume(raceWeek) < plan.weekVolume(raceWeek - 1), "${method.id} runs=$runs AC 69 race week")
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

        // Ceilings as factors of current volume: at it, well above it, and effectively none (AC 54).
        private val CEILING_FACTORS = listOf(1.0, 3.0, 1e6)
        private val AWAY_CEILING_FACTORS = listOf(1.0, 1e6)

        private val OFF_DAYS = listOf(emptySet(), setOf(DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY))
        private val LONG_RUN_DAYS = listOf(DayOfWeek.SUNDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY)

        // Saturday is unavailable in the second day set, so a Saturday race lands on an unavailable weekday (AC 57).
        private val RACE_DAYS = listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.TUESDAY)

        /** [day] of week [week] from the default start's Monday. */
        private fun day(
            week: Int,
            day: DayOfWeek,
        ): LocalDate =
            PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY).plusWeeks(week.toLong()).with(TemporalAdjusters.nextOrSame(day))

        private fun days(
            first: LocalDate,
            count: Long,
        ) = first..first.plusDays(count - 1)

        // The first taper week of a [weeks]-week plan to a race in its last week, from any start weekday.
        private fun firstTaperWeek(weeks: Int) = weeks - 3

        /** The away axis's stretches (SPEC AC 195), as date ranges for a plan of the given weeks and race date. */
        private val AWAY_STRETCHES: Map<String, (Int, LocalDate) -> List<ClosedRange<LocalDate>>> =
            mapOf(
                "none" to { _, _ -> emptyList() },
                "2 days" to { _, _ -> listOf(days(day(3, DayOfWeek.TUESDAY), 2)) },
                "3 days on the long-run day" to { _, _ -> listOf(days(day(3, DayOfWeek.FRIDAY), 3)) },
                "7-day build week" to { _, _ -> listOf(days(day(4, DayOfWeek.MONDAY), 7)) },
                "back-to-back 3 + 4 days" to
                    { _, _ -> listOf(days(day(3, DayOfWeek.WEDNESDAY), 3), days(day(3, DayOfWeek.SATURDAY), 4)) },
                "3 days in the first taper week" to { weeks, _ -> listOf(days(day(firstTaperWeek(weeks), DayOfWeek.TUESDAY), 3)) },
                "7 days ending 3 days before race day" to { _, race -> listOf(race.minusDays(9)..race.minusDays(3)) },
                "the lead-in's long-run day" to { _, _ -> listOf(days(day(0, DayOfWeek.SUNDAY), 1)) },
                "35 days" to { _, _ -> listOf(days(day(2, DayOfWeek.MONDAY), 35)) },
            )

        // A cap the Thursday limited weekday and the peak week's limited days take (SPEC AC 197).
        private const val THIRTY_MINUTES_SEC = 1800
        private const val FORTY_FIVE_MINUTES_SEC = 2700

        /** The limited axis's limits (SPEC AC 197): dated limited days and limited weekdays for a plan of the given weeks. */
        private val LIMITS: Map<String, (Int) -> Pair<PlanAvailability, Map<DayOfWeek, Int?>>> =
            mapOf(
                "no limited days" to { _ -> PlanAvailability.NONE to emptyMap() },
                "Thursday limited to 30 min" to { _ -> PlanAvailability.NONE to mapOf(DayOfWeek.THURSDAY to THIRTY_MINUTES_SEC) },
                "Thursday limited with no cap" to { _ -> PlanAvailability.NONE to mapOf(DayOfWeek.THURSDAY to null) },
                "the peak week limited to 45 min" to { weeks ->
                    val peak = firstTaperWeek(weeks) - 1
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

        @JvmStatic
        fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())

        /** 5 to 9 mi a week over 3 to 5 runs, to every race from a 5K to a marathon, in a 16-week plan. */
        @JvmStatic
        fun lowVolumeCases(): List<LowVolumeCase> =
            methods().flatMap { method ->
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
            return methods().flatMap { method ->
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

        /** The away axis (SPEC AC 195); the ceiling alternates between the athlete's volume and none. */
        @JvmStatic
        fun awayGrid(): List<AwayCase> {
            var index = 0
            return methods().flatMap { method ->
                listOf(3, 5).flatMap { runs ->
                    listOf(12, 18).flatMap { weeks ->
                        AWAY_STRETCHES.keys.map {
                            AwayCase(
                                method,
                                runs,
                                weeks,
                                it,
                                AWAY_CEILING_FACTORS[index++ % AWAY_CEILING_FACTORS.size],
                            )
                        }
                    }
                }
            }
        }

        /** The limited axis (SPEC AC 197). */
        @JvmStatic
        fun limitedGrid(): List<LimitedCase> =
            methods().flatMap { method ->
                listOf(3, 5).flatMap { runs ->
                    listOf(12, 18).flatMap { weeks -> LIMITS.keys.map { LimitedCase(method, runs, weeks, it) } }
                }
            }

        /** Singles' sessions hold a 5 mi week to fewer runs through the peak, so its case is at 8 mi. */
        @JvmStatic
        fun rampBackCases(): List<Arguments> = listOf(Arguments.of(MethodId.DANIELS, 5), Arguments.of(MethodId.SINGLES, 8))

        /** The ceiling setting the peak (1×) and the safe-ramp peak setting it (unbounded); Singles 1× is disabled. */
        @JvmStatic
        fun taperCases(): List<TaperCase> =
            listOf(TaperCase(DanielsMethod(), 1.0), TaperCase(DanielsMethod(), 1e6), TaperCase(SinglesMethod(), 1e6))

        /** The full product over the other axes; long-run and race weekdays rotate across it by case index. */
        @JvmStatic
        fun grid(): List<Case> {
            var index = 0
            return listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                OFF_DAYS.flatMap { off ->
                    (3..7).filter { it <= DayOfWeek.entries.size - off.size }.flatMap { runs ->
                        listOf(6, 7, 12, 18, 30).flatMap { weeks ->
                            listOf(TEN_K_M, MARATHON_M).flatMap { race ->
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
}
