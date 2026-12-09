package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Daniels' mileage bands in generated plans and in the checks that judge them ([DanielsBands]). */
class DanielsBandsTest {
    private val mile = METERS_PER_MILE
    private val tolerance = ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)

    private fun daniels(
        distanceM: Double,
        runs: Int,
        weeks: Int,
        miles: Double,
        vdot: Double,
        unit: DistanceUnit = DistanceUnit.MI,
        longestMiles: Double? = null,
        ceiling: PlanGrid.Ceiling = PlanGrid.Ceiling.BLANK,
    ): GeneratedPlan {
        val case =
            PlanGrid.Case(
                DanielsMethod(),
                distanceM,
                runs,
                weeks,
                miles,
                ceiling,
                vdot,
                unit,
                downWeeks = false,
                pastPeak = false,
                longestMiles = longestMiles,
            )
        return (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan
    }

    private fun maxRun(plan: GeneratedPlan): Double = PlanFixtures.maxRun(plan.spec, plan.bands)

    @Test
    fun `an Upper week keeps its long run within 25 percent and every run within 150 minutes, at 4 to 7 runs`() {
        for (runs in 4..7) {
            for (vdot in listOf(33.8, 50.0)) {
                for (miles in listOf(45.0, 55.0)) {
                    for ((distance, unit) in listOf(HALF_MARATHON_M to DistanceUnit.MI, MARATHON_M to DistanceUnit.KM)) {
                        val plan = daniels(distance, runs, 16, miles, vdot, unit)
                        val cap = maxRun(plan)
                        assertEquals(cap, plan.intent.danielsMaxRun)
                        plan.weeks.filter { it.phase != null && it.volume >= DanielsBands.UPPER_FROM_M }.forEach { week ->
                            val workouts = plan.workouts.filter { it.weekIndex == week.index && it.kind != WorkoutKind.RACE }
                            val label = "r$runs vdot$vdot $miles mi ${unit.name} week ${week.index}"
                            workouts.forEach { assertTrue(it.volume <= cap + 1e-6, "$label: ${it.volume} over $cap") }
                            workouts.filter { it.kind == WorkoutKind.LONG }.forEach {
                                assertTrue(
                                    it.volume <= DanielsBands.UPPER_LONG_RUN_SHARE * week.volume + tolerance + 1e-6,
                                    "$label long ${it.volume}",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `an Upper plan builds past 40 mi a week, capped by its runs at 150 minutes, never collapsing under the cap`() {
        for (runs in 4..7) {
            val plan = daniels(HALF_MARATHON_M, runs, 16, 38.0, 50.0)
            val cap = runs * maxRun(plan)
            val peak = RacePlanFit.peak(plan)
            assertTrue(peak > 45 * mile, "r$runs peaks at ${peak / mile} mi")
            // Every full build week holds at least the least of its level and its runs at the cap, give or take rounding.
            val levels = checkNotNull(plan.intent.levels).weeks
            (1..plan.spec.buildWeeks).forEach { fullWeek ->
                val week = plan.weeks[plan.spec.weekIndex(fullWeek)]
                val floor = minOf(levels[fullWeek - 1], cap) - runs * ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)
                assertTrue(week.volume >= floor - 1e-6, "r$runs week $fullWeek ${week.volume / mile} under ${floor / mile}")
            }
        }
    }

    @Test
    fun `a 3-run plan stays under the Upper band, and one already in it holds its volume with every run within 150 minutes`() {
        val under = daniels(HALF_MARATHON_M, 3, 19, 30.0, 50.0)
        assertTrue(under.weeks.all { it.volume < DanielsBands.UPPER_FROM_M }, "${under.weeks.map { it.volume / mile }}")
        assertEquals(maxRun(under), under.intent.danielsMaxRun)

        val inBand = daniels(HALF_MARATHON_M, 3, 12, 45.0, 50.0)
        val cap = maxRun(inBand)
        assertNotNull(inBand.intent.danielsMaxRun)
        inBand.workouts.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.volume <= cap + 1e-6, "$it over $cap") }
        val build = (1..inBand.spec.buildWeeks).map { inBand.weeks[inBand.spec.weekIndex(it)].volume }
        assertTrue(build.all { it <= 45 * mile + 1e-6 }, "no rise past the current volume: ${build.map { it / mile }}")
        // Week 1 is held by the per-run guard of the 13.5 mi recent long run; from week 2 the plan holds its volume.
        assertTrue(build.drop(1).all { it >= minOf(45 * mile, 3 * cap) - tolerance - 1e-6 }, "held: ${build.map { it / mile }}")
    }

    @Test
    fun `a week its time away splits evenly between two runs holds each within 150 minutes`() {
        // 70 mi over 5 runs at VDOT 33.8: three run days of week 4 away leave two, each half of a week over 23 mi.
        val request =
            PlanGrid
                .request(
                    PlanGrid.Case(
                        DanielsMethod(),
                        HALF_MARATHON_M,
                        5,
                        16,
                        70.0,
                        PlanGrid.Ceiling.BLANK,
                        33.8,
                        DistanceUnit.MI,
                        downWeeks = false,
                        pastPeak = false,
                    ),
                ).let { it.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(it)) }
        val days =
            PlanFixtures
                .spec(request)
                .let { schedule(it).runDays }
                .filter { it != kotlinx.datetime.DayOfWeek.SUNDAY }
                .take(3)
        val away =
            PlanFixtures.away(
                *days.map { day -> PlanFixtures.day(4, java.time.DayOfWeek.valueOf(day.name)).let { it..it } }.toTypedArray(),
            )
        val plan = PlanGenerator.generate(PlanFixtures.spec(request.copy(availability = away)))
        val week = plan.workouts.filter { it.weekIndex == 4 }
        val cap = maxRun(plan)
        assertEquals(2, week.size, "$week")
        week.forEach { assertTrue(it.volume <= cap + 1e-6, "$it over $cap") }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a Starter week runs its T session easy at the same volume until its T work reaches 3 mi, and a Standard week keeps it`() {
        val starter = daniels(FIVE_K_M, 5, 12, 15.0, 45.0)
        val standard = daniels(FIVE_K_M, 5, 12, 32.0, 45.0)
        val tWeeks = { plan: GeneratedPlan ->
            plan.workouts
                .filter { it.kind == WorkoutKind.QUALITY && PlanFixtures.zoneVolume(it, Zone.T, plan.bands, VolumeUnit.DISTANCE_M) > 0.0 }
                .map { it.weekIndex }
        }
        // Every week of the 15 mi runner is under 25 mi a week, race week included (it reads the peak's band).
        assertTrue(RacePlanFit.peak(starter) < DanielsBands.STARTER_BELOW_M)
        assertEquals(emptyList(), tWeeks(starter))
        assertTrue(starter.workouts.any { it.kind == WorkoutKind.QUALITY }, "R and I sessions stay")
        assertTrue(tWeeks(standard).isNotEmpty())
        // The run that replaces a T session keeps the session's day and volume: the plan with T work and without it
        // differ in nothing else.
        val asEasy =
            starter.workouts.filter {
                it.kind == WorkoutKind.EASY &&
                    it.steps.size == 1 &&
                    it.date.dayOfWeek == schedule(starter.spec).qualityDays.single()
            }
        assertTrue(asEasy.isNotEmpty(), "T weeks run easy on their quality day")
    }

    @Test
    fun `a long run keeps a Daniels plan's stored cap in every week and the Upper share at 40 mi, and no cap means the method's share`() {
        val cap = 13.7 * mile
        val upper = PlanIntent(danielsMaxRun = cap)
        val daniels = DanielsMethod()
        // 52 mi over 5 runs: a 12 mi long run is 23% of it, a 15 mi one 29% (under 35% but over 25%).
        assertTrue(upper.longRunPassesShare(daniels, 12 * mile, listOf(12.0, 10.0, 10.0, 10.0, 10.0).map { it * mile }))
        assertFalse(upper.longRunPassesShare(daniels, 15 * mile, listOf(15.0, 10.0, 10.0, 10.0, 7.0).map { it * mile }))
        assertTrue(PlanIntent().longRunPassesShare(daniels, 15 * mile, listOf(15.0, 10.0, 10.0, 10.0, 7.0).map { it * mile }))
        assertTrue(upper.longRunPassesShare(SinglesMethod(), 15 * mile, listOf(15.0, 10.0, 10.0, 10.0, 7.0).map { it * mile }))
        // Within 25% but past 150 minutes; and a 3-run week, not held to 25%, still held to 150 minutes.
        assertFalse(upper.longRunPassesShare(daniels, 14 * mile, listOf(14.0, 13.0, 13.0, 13.0, 13.0).map { it * mile }))
        assertTrue(upper.longRunPassesShare(daniels, 13.5 * mile, listOf(13.5, 13.5, 13.0).map { it * mile }))
        assertFalse(upper.longRunPassesShare(daniels, 14 * mile, listOf(14.0, 13.5, 13.0).map { it * mile }))
        // Under 40 mi the Upper share does not apply, the cap still does.
        assertTrue(upper.longRunPassesShare(daniels, 12 * mile, listOf(12.0, 9.0, 9.0, 9.0).map { it * mile }))
        assertFalse(upper.longRunPassesShare(daniels, 14 * mile, listOf(14.0, 9.0, 9.0, 4.0).map { it * mile }))
    }

    @Test
    fun `the Checks card judges a Daniels plan by the cap stored in its intent`() {
        val plan = daniels(MARATHON_M, 5, 16, 55.0, 33.8)
        val today = PlanFixtures.TODAY.let { kotlinx.datetime.LocalDate(it.year, it.monthValue, it.dayOfMonth) }
        PlanFixtures.assertIntentHolds(plan)
        val stricter = plan.copy(intent = plan.intent.copy(danielsMaxRun = maxRun(plan) - mile))
        val findings = RulesEngine.planChecks(stricter, today).mapNotNull { it.finding }.filter { it.ruleId == RuleIds.rule(2) }
        assertTrue(findings.isNotEmpty(), "rule 2 reads the stored cap")
        assertTrue(findings.any { "150 minutes" in it.reason }, findings.joinToString { it.reason })
    }

    @Test
    fun `every Daniels run stays within 150 minutes at easy pace, in every band`() {
        // 33 mi a week over 3 runs, VDOT 33.8: a Standard-band marathon whose long runs main built past 150 minutes.
        val plan = daniels(MARATHON_M, 3, 19, 33.0, 33.8, DistanceUnit.KM)
        val cap = maxRun(plan)
        assertTrue(cap < DanielsBands.paceMaxRun(plan.bands.e.slowSecPerMi) + 1e-6, "no current-volume waiver here")
        assertTrue(plan.weeks.all { it.volume < DanielsBands.UPPER_FROM_M })
        assertEquals(cap, plan.intent.danielsMaxRun)
        plan.workouts.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.volume <= cap + 1e-6, "$it over $cap") }
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a 4-run Upper week held to its 25 percent share still builds its whole target, never under current volume`() {
        // 45 mi a week on 4 runs: a long run of 25% rounded down held every run under a quarter of the week.
        for ((miles, ceiling) in listOf(
            45.0 to PlanGrid.Ceiling.TIMES_1_3,
            45.0 to PlanGrid.Ceiling.BLANK,
            52.0 to PlanGrid.Ceiling.BLANK,
        )) {
            val plan = daniels(HALF_MARATHON_M, 4, 16, miles, 33.8, ceiling = ceiling)
            val build = (2..plan.spec.buildWeeks).map { plan.weeks[plan.spec.weekIndex(it)].volume }
            assertTrue(build.all { it >= miles * mile - tolerance }, "$miles $ceiling ${build.map { it / mile }}")
            PlanFixtures.assertIntentHolds(plan)
        }
    }

    @Test
    fun `a plan never builds under its current volume, its runs past 150 minutes only as far as holding it needs`() {
        // 60 mi a week at VDOT 38, whose 150 minutes is about 13.6 mi: 4 runs of it hold 54.6 mi, 3 runs 41 mi.
        for (runs in listOf(4, 3)) {
            val plan = daniels(HALF_MARATHON_M, runs, 16, 60.0, 38.0, longestMiles = 18.0)
            val pace = DanielsBands.paceMaxRun(plan.bands.e.slowSecPerMi)
            val cap = checkNotNull(plan.intent.danielsMaxRun)
            assertEquals(VolumeMath.ceilUnits(60 * mile / runs, 0.1 * mile) * 0.1 * mile, cap, 1e-6)
            assertTrue(cap > pace)
            // Every full week from week 2 holds the current volume, give or take an even week's rounding; week 1 keeps the
            // per-run guard of the 18 mi recent long run.
            val build = (2..plan.spec.buildWeeks).map { plan.weeks[plan.spec.weekIndex(it)].volume }
            assertTrue(build.all { it >= 60 * mile - tolerance }, "r$runs ${build.map { it / mile }}")
            plan.workouts.filter { it.kind != WorkoutKind.RACE }.forEach { assertTrue(it.volume <= cap + 1e-6, "$it over $cap") }
            PlanFixtures.assertIntentHolds(plan)
            // The note asks for the runs that would keep every run within 150 minutes.
            val fit = checkNotNull(RacePlanFit.fit(plan))
            assertTrue(fit.capWaived)
            val lines =
                RaceReadiness
                    .note(
                        HALF_MARATHON_M,
                        ReadinessSignals(60 * mile, 18 * mile, runs, null, 26),
                        MethodId.DANIELS,
                        plan.spec.startDate,
                        checkNotNull(plan.spec.raceDate),
                        false,
                    ).lines({ _, v -> "${formatDecimal(v / mile)} mi" }, { _, v -> "${formatDecimal(v / mile)} mi" }, {
                        "half marathon"
                    }, PlanReadinessState.Assessed(GeneratedPlanReadiness(fit)))
            val waiver = lines.last().text
            assertTrue(
                waiver.startsWith("To keep your current 60 mi a week on $runs runs, this plan's runs go past Daniels' 150-minute cap"),
                waiver,
            )
            assertTrue(waiver.endsWith("With 5 runs a week, every run could stay within it."), waiver)
        }
    }

    @Test
    fun `the waiver line never asks for more runs than the athlete has free days`() {
        // 60 mi a week on 3 runs, 4 weekdays unavailable: 150 minutes at the fixture's easy pace takes 4 runs.
        val request =
            PlanFixtures.request(
                DanielsMethod(),
                weeks = 16,
                runsPerWeek = 3,
                unavailableDays = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY),
                raceDistanceM = HALF_MARATHON_M,
                ceiling = 60 * mile,
                currentVolume = 60 * mile,
                recentLongestRun = 18 * mile,
            )
        val plan = assertNotNull(PlanRequestValidator.plan(request))
        val fit = assertNotNull(RacePlanFit.fit(plan))
        assertTrue(fit.capWaived, "$fit")
        assertEquals(3, fit.freeDays)
        assertTrue(assertNotNull(fit.runsWithinCap) > 3, "$fit")
        val waiver = waiverLine(plan, fit, 3)
        assertTrue(waiver.endsWith("Freeing more days to run would bring them within it."), waiver)
        assertTrue(waiverLine(plan, fit.copy(freeDays = 7), 3).endsWith("runs a week, every run could stay within it."))
    }

    private fun waiverLine(
        plan: GeneratedPlan,
        fit: PlanFit,
        runs: Int,
    ): String =
        RaceReadiness
            .note(
                HALF_MARATHON_M,
                ReadinessSignals(60 * mile, 18 * mile, runs, null, 26),
                MethodId.DANIELS,
                plan.spec.startDate,
                checkNotNull(plan.spec.raceDate),
                false,
            ).lines({ _, v -> "${formatDecimal(v / mile)} mi" }, { _, v -> "${formatDecimal(v / mile)} mi" }, {
                "half marathon"
            }, PlanReadinessState.Assessed(GeneratedPlanReadiness(fit)))
            .last()
            .text
}
