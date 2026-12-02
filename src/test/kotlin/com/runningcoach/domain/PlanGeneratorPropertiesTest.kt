package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Plan-shape properties over a grid of methods, run counts, lengths, unavailable days, long-run and race weekdays,
 * races and ceilings. Volumes are summed from each workout's steps, never read from the generator's own figures.
 */
class PlanGeneratorPropertiesTest {
    /** [ceiling] is a factor of the plan's minimum ceiling, or null for [ABSOLUTE_CEILINGS]. */
    data class Case(
        val method: TrainingMethod,
        val runsPerWeek: Int,
        val weeks: Int,
        val unavailableDays: Set<DayOfWeek>,
        val longRunDay: DayOfWeek,
        val raceDay: DayOfWeek,
        val raceDistanceM: Double,
        val ceiling: Double?,
    ) {
        override fun toString() =
            "${method.id} runs=$runsPerWeek weeks=$weeks off=$unavailableDays long=$longRunDay race=$raceDay " +
                "$raceDistanceM m ceiling ${ceiling?.let { "×$it" } ?: "absolute"}"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("grid")
    fun `every generated plan keeps the plan-shape properties`(case: Case) {
        val request =
            PlanFixtures.request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runsPerWeek,
                unavailableDays = case.unavailableDays,
                longRunDay = case.longRunDay,
                raceDistanceM = case.raceDistanceM,
                raceDay = case.raceDay,
            )
        val plan =
            case.ceiling?.let { PlanFixtures.plan(request, it) }
                ?: PlanFixtures.planAt(request, ABSOLUTE_CEILINGS.getValue(case.method.id))
        val spec = plan.spec
        val method = spec.method
        val unit = method.volumeUnit
        val bands = plan.bands
        val raceWeek = spec.weeks - 1
        val nonRace = plan.workouts.filter { it.kind != WorkoutKind.RACE }
        val weekVolume = { week: Int -> PlanFixtures.weekStepVolume(plan, week, unit) }

        assertEquals(DayOfWeek.MONDAY, spec.startDate.dayOfWeek, "AC 55 start")
        plan.workouts.forEach { assertEquals(ChronoUnit.DAYS.between(spec.startDate, it.date).toInt(), it.day, "day offset of $it") }
        assertEquals(plan.workouts.sortedBy { it.day }, plan.workouts, "workouts in day order")
        plan.workouts.forEach { assertEquals(PlanFixtures.stepVolume(it, unit), it.volume, 1e-6, "reported volume of $it") }

        val race = plan.workouts.single { it.kind == WorkoutKind.RACE }
        assertEquals(request.raceDate, race.date, "AC 56 race date")
        assertEquals(raceWeek, race.weekIndex, "race in the week after the last training week")

        nonRace.forEach { assertTrue(it.date.dayOfWeek !in case.unavailableDays, "AC 57 ${it.date.dayOfWeek} unavailable: $it") }

        for (week in 0 until raceWeek) {
            val workouts = plan.workouts.filter { it.weekIndex == week }
            assertEquals(case.runsPerWeek, workouts.size, "AC 58 runs in week $week")
            val longDate =
                spec.startDate.plusWeeks(week.toLong()).with(
                    java.time.temporal.TemporalAdjusters
                        .nextOrSame(case.longRunDay),
                )
            val longExpected = ChronoUnit.DAYS.between(longDate, spec.raceDate) >= LONG_RUN_TAPER_DAYS
            assertEquals(if (longExpected) 1 else 0, workouts.count { it.kind == WorkoutKind.LONG }, "long runs in week $week")
        }
        plan.workouts.filter { it.kind == WorkoutKind.LONG }.forEach { assertEquals(case.longRunDay, it.date.dayOfWeek, "AC 59 $it") }

        // COR-2: the taper keeps the long run and quality sessions clear of the days before the race.
        for (workout in nonRace) {
            val daysBefore = ChronoUnit.DAYS.between(workout.date, spec.raceDate)
            if (workout.kind == WorkoutKind.LONG) assertTrue(daysBefore >= LONG_RUN_TAPER_DAYS, "long run $daysBefore days before the race")
            if (workout.kind ==
                WorkoutKind.QUALITY
            ) {
                assertTrue(daysBefore >= QUALITY_TAPER_DAYS, "session $daysBefore days before the race")
            }
        }

        for (week in 0..raceWeek) {
            assertTrue(weekVolume(week) <= spec.volumeCeiling + 1e-6, "AC 60 week $week ${weekVolume(week)} > ${spec.volumeCeiling}")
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
        val exceptions = (0..raceWeek).filter(shareExceeded)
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

        if (method.id == MethodId.DANIELS) {
            val volumes = (0..raceWeek).map(weekVolume)
            val peak = raceWeek - 3
            volumes.forEachIndexed { week, v -> assertTrue(v <= volumes[peak] + 1e-6, "AC 69 week $week $v above peak ${volumes[peak]}") }
            for (week in peak + 1..raceWeek) assertTrue(volumes[week] < volumes[week - 1], "AC 69 week $week not below week ${week - 1}")
        }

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

        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(startDate = spec.startDate.plusDays(1))) }
        assertThrows<IllegalArgumentException> { PlanGenerator.generate(spec.copy(weeks = spec.weeks + 1)) }
        assertThrows<IllegalArgumentException> {
            PlanGenerator.generate(
                spec.copy(volumeCeiling = PlanGenerator.minimumCeiling(spec) * 0.9),
            )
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
                    ChronoUnit.DAYS.between(lastSession.date, raceDate) >= QUALITY_TAPER_DAYS,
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
        // Days the last long run and the last quality session keep clear of the race (COR-2).
        private const val LONG_RUN_TAPER_DAYS = 6L
        private const val QUALITY_TAPER_DAYS = 4L

        // Realistic upper weekly ceilings every grid plan fits under: 60 mi, 7.5 h.
        private val ABSOLUTE_CEILINGS = mapOf(MethodId.DANIELS to 60 * METERS_PER_MILE, MethodId.SINGLES to 450.0 * 60)

        private val OFF_DAYS = listOf(emptySet(), setOf(DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY))
        private val LONG_RUN_DAYS = listOf(DayOfWeek.SUNDAY, DayOfWeek.WEDNESDAY, DayOfWeek.SATURDAY)

        // Saturday is unavailable in the second day set, so a Saturday race lands on an unavailable weekday (AC 57).
        private val RACE_DAYS = listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.TUESDAY)

        @JvmStatic
        fun raceDays(): List<DayOfWeek> = DayOfWeek.entries

        /** The full product over the other axes; long-run and race weekdays rotate across it by case index. */
        @JvmStatic
        fun grid(): List<Case> {
            var index = 0
            return listOf(DanielsMethod(), SinglesMethod()).flatMap { method ->
                OFF_DAYS.flatMap { off ->
                    (3..7).filter { it <= DayOfWeek.entries.size - off.size }.flatMap { runs ->
                        listOf(6, 7, 12, 18, 30).flatMap { weeks ->
                            listOf(TEN_K_M, MARATHON_M).flatMap { race ->
                                listOf(1.0, 1.5, 3.0, null).map { ceiling ->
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
