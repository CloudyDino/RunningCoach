package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProgressionTest {
    private val mile = METERS_PER_MILE
    private val tolerance = 1e-9

    private fun assertLevels(
        expected: List<Double>,
        actual: List<Double>,
    ) {
        assertEquals(expected.size, actual.size, "levels $actual")
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, tolerance, "levels $actual") }
    }

    @Test
    fun `build from current holds each level 4 weeks then rises 1 mi per weekly run (AC 47)`() {
        val levels = ProgressionRule.levels(20 * mile, 3, ProgressionRule.perSessionStep(VolumeUnit.DISTANCE_M, null), 9)

        assertLevels(listOf(20, 20, 20, 20, 23, 23, 23, 23, 26).map { it * mile }, levels)
    }

    @Test
    fun `singles time step is a mile at the E fast bound rounded to the minute and the rise is one step per run (AC 48)`() {
        val step = ProgressionRule.perSessionStep(VolumeUnit.TIME_SEC, 500.0)
        // From 2 h a week, whose 30% (36 min) is more than the 24 min of three steps.
        val levels = ProgressionRule.levels(7200.0, 3, step, 5)

        assertEquals(480.0, step)
        assertLevels(listOf(7200.0, 7200.0, 7200.0, 7200.0, 7200.0 + 3 * 480.0), levels)
    }

    @Test
    fun `singles time step rounds a part minute up when nearer the next minute (AC 48)`() {
        val step = ProgressionRule.perSessionStep(VolumeUnit.TIME_SEC, 530.0)

        assertEquals(540.0, step)
        assertEquals(4 * 540.0, maxRise(10800.0, 4, step), tolerance)
    }

    @Test
    fun `singles time step without an E band uses the 10 minute app default`() {
        assertEquals(600.0, ProgressionRule.perSessionStep(VolumeUnit.TIME_SEC, null))
    }

    /**
     * A [runs]-run Daniels Base plan for an athlete whose history holds [pastMiles] a week 10 to 12 weeks back and
     * [currentMiles] a week in the 4 completed weeks before today, the last run of each week a 4 mi long run.
     */
    private fun planFromHistory(
        currentMiles: Double,
        pastMiles: Double,
        runs: Int,
        weeks: Int,
    ): GeneratedPlan {
        val today = PlanFixtures.TODAY.toKotlinLocalDate()
        val monday = mondayOnOrBefore(today)
        val history =
            ((1..4).map { it to currentMiles } + (10..12).map { it to pastMiles }).flatMap { (weeksBack, miles) ->
                val start = monday.minus(weeksBack, DateTimeUnit.WEEK)
                val easy = (miles - 4.0) / (runs - 1)
                (0 until runs).map { i ->
                    val day = start.plus(i, DateTimeUnit.DAY)
                    val distance = (if (i == runs - 1) 4.0 else easy) * mile
                    RunActivity("$weeksBack-$i", LocalDateTime(day, LocalTime(7, 0)), "Run", distance, 3600, 3600, false, null)
                }
            }
        val basis = Analytics.volumeBasis(history, today, VolumeUnit.DISTANCE_M, emptyList(), emptyList())
        val request =
            PlanFixtures
                .request(DanielsMethod(), runsPerWeek = runs, planType = PlanType.BASE, baseWeeks = weeks)
                .copy(basis = basis)
        return PlanFixtures.generate(request)
    }

    /** [plan]'s full weeks' volumes in miles, as built before any away day scales them. */
    private fun fullWeekMiles(plan: GeneratedPlan): List<Double> =
        plan.weeks.filter { it.fullWeek != null }.map { PlanFixtures.plannedWeekVolume(plan, it.index, VolumeUnit.DISTANCE_M) / mile }

    @Test
    fun `a current volume just under a past block builds from current volume, its first level held 4 weeks (user decision 2026-12-15)`() {
        val plan = planFromHistory(currentMiles = 8.5, pastMiles = 9.3, runs = 4, weeks = 8)

        assertEquals(8.5 * mile, plan.spec.currentVolume, 1e-6)
        assertLevels(listOf(8.5, 8.5, 8.5, 8.5, 11.05, 11.05, 11.05, 11.05).map { it * mile }, checkNotNull(plan.intent.levels).weeks)
        val rounding = ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M) / mile
        val built = fullWeekMiles(plan)
        (0 until 4).forEach { assertEquals(8.5, built[it], rounding, "full week ${it + 1}") }
        // Week 5 rises toward its 11.05 mi level, as far as the weekly build-rise cap over week 4 as built allows.
        assertTrue(built[4] > 10.5 && built[4] <= 11.05 + rounding, "full week 5: ${built[4]}")
    }

    @Test
    fun `a past block twice current volume is not regained, the plan builds from current volume at the build rise`() {
        val plan = planFromHistory(currentMiles = 10.0, pastMiles = 20.0, runs = 5, weeks = 12)

        // Each rise is the lesser of five 1 mi steps and 30% of the level: 3 mi from 10 mi, then 3.9 mi from 13 mi.
        assertLevels(
            (List(4) { 10.0 } + List(4) { 13.0 } + List(4) { 16.9 }).map { it * mile },
            checkNotNull(plan.intent.levels).weeks,
        )
    }

    @Test
    fun `no build weeks gives no levels`() {
        assertEquals(emptyList<Double>(), ProgressionRule.levels(20.0, 3, 1.0, 0))
    }

    @Test
    fun `a build rise is capped at 10 steps however many runs a week`() {
        // From 40, whose 30% is 12, more than the 10 steps.
        assertEquals(10.0, maxRise(40.0, 12, 1.0), tolerance)
        assertEquals(50.0, ProgressionRule.levels(40.0, 12, 1.0, 5).last(), tolerance)
    }

    @Test
    fun `a build rise is at most 30 percent of the level it rises from, each level still held`() {
        val mile = METERS_PER_MILE
        // 6 mi a week over 7 runs: seven 1 mi steps would make 13 mi, but 30% of 6 mi is 1.8 mi (user decision 2026-12-14).
        assertLevels(
            listOf(6.0, 6.0, 6.0, 6.0, 7.8, 7.8, 7.8, 7.8, 10.14).map { it * mile },
            ProgressionRule.levels(6 * mile, 7, mile, 9),
        )
        // Singles, 1 h a week over 3 runs of an 8 min step: 18 min, not 24.
        assertEquals(1080.0, maxRise(3600.0, 3, 480.0), tolerance)
        // A Post-race rebuild takes the whole rise.
        assertEquals(13 * mile, ProgressionRule.levels(6 * mile, 7, mile, 5, riseCapped = false).last(), tolerance)
    }

    @Test
    fun `the per-run limit is the larger baseline plus one step`() {
        assertEquals(9.0, ProgressionRule.perRunLimit(8.0, 6.0, 1.0))
        assertEquals(11.0, ProgressionRule.perRunLimit(8.0, 10.0, 1.0))
    }

    @Test
    fun `the baseline run is floored at current over runs per week when there is no recent run or the floor is set`() {
        assertEquals(3.0, ProgressionRule.baselineRun(3.0, 12.0, 3, floor = false, roundingStep = 1.0, minimumRun = 1.0))
        assertEquals(4.0, ProgressionRule.baselineRun(null, 12.0, 3, floor = false, roundingStep = 1.0, minimumRun = 1.0))
        assertEquals(4.0, ProgressionRule.baselineRun(3.0, 12.0, 3, floor = true, roundingStep = 1.0, minimumRun = 1.0))
        assertEquals(6.0, ProgressionRule.baselineRun(6.0, 12.0, 3, floor = true, roundingStep = 1.0, minimumRun = 1.0))
    }

    @Test
    fun `the baseline run is never under the method's shortest run, a recent run's included (COR-4)`() {
        assertEquals(2.0, ProgressionRule.baselineRun(null, 3.0, 5, floor = false, roundingStep = 1.0, minimumRun = 2.0))
        assertEquals(2.0, ProgressionRule.baselineRun(0.5, 3.0, 5, floor = true, roundingStep = 1.0, minimumRun = 2.0))
        assertEquals(2.0, ProgressionRule.baselineRun(0.5, 3.0, 5, floor = false, roundingStep = 1.0, minimumRun = 2.0))
        // A Singles recent run of 15 min is a 20 min baseline.
        val singles = SinglesMethod()
        assertEquals(
            singles.easyRunMinimum,
            ProgressionRule.baselineRun(15.0 * 60, 100.0 * 60, 5, floor = false, roundingStep = 60.0, minimumRun = singles.easyRunMinimum),
        )
    }

    @Test
    fun `a race is left out of its week's volume only when it is longer than the current week`() {
        assertTrue(ProgressionRule.raceLeftOutOfVolume(MARATHON_M, 25 * METERS_PER_MILE))
        assertFalse(ProgressionRule.raceLeftOutOfVolume(MARATHON_M, MARATHON_M))
        assertFalse(ProgressionRule.raceLeftOutOfVolume(TEN_K_M, 25 * METERS_PER_MILE))
        assertFalse(ProgressionRule.raceLeftOutOfVolume(MARATHON_M, null))
    }

    /** The largest one-week rise from [previous]: the level [ProgressionRule.allowedAfter] gives once its hold is done. */
    private fun maxRise(
        previous: Double,
        runsPerWeek: Int,
        step: Double,
    ): Double = ProgressionRule.allowedAfter(previous, Int.MAX_VALUE, runsPerWeek, step) - previous
}
