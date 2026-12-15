package com.runningcoach.domain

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
        val levels = ProgressionRule.levels(20 * mile, null, 3, ProgressionRule.perSessionStep(VolumeUnit.DISTANCE_M, null), 9)

        assertLevels(listOf(20, 20, 20, 20, 23, 23, 23, 23, 26).map { it * mile }, levels)
    }

    @Test
    fun `singles time step is a mile at the E fast bound rounded to the minute and the rise is one step per run (AC 48)`() {
        val step = ProgressionRule.perSessionStep(VolumeUnit.TIME_SEC, 500.0)
        // From 2 h a week, whose 30% (36 min) is more than the 24 min of three steps.
        val levels = ProgressionRule.levels(7200.0, null, 3, step, 5)

        assertEquals(480.0, step)
        assertLevels(listOf(7200.0, 7200.0, 7200.0, 7200.0, 7200.0 + 3 * 480.0), levels)
    }

    @Test
    fun `singles time step rounds a part minute up when nearer the next minute (AC 48)`() {
        val step = ProgressionRule.perSessionStep(VolumeUnit.TIME_SEC, 530.0)

        assertEquals(540.0, step)
        assertEquals(4 * 540.0, maxRise(10800.0, null, 4, step), tolerance)
    }

    @Test
    fun `singles time step without an E band uses the 10 minute app default`() {
        assertEquals(600.0, ProgressionRule.perSessionStep(VolumeUnit.TIME_SEC, null))
    }

    @Test
    fun `regain climbs the tiers of established volume two weeks each and never above it (AC 49)`() {
        val levels = ProgressionRule.levels(10.0, 40.0, 3, 1.0, 10)

        assertLevels(listOf(10.0, 10.0, 40.0 / 3, 40.0 / 3, 20.0, 20.0, 30.0, 30.0, 40.0, 40.0), levels)
        assertTrue(levels.all { it <= 40.0 })
    }

    @Test
    fun `regain skips tiers at or below current and starts at the first tier above it (AC 49)`() {
        assertLevels(listOf(25.0, 25.0, 30.0, 30.0, 40.0, 40.0), ProgressionRule.levels(25.0, 40.0, 3, 1.0, 6))
        assertLevels(listOf(20.0, 20.0, 30.0, 30.0, 40.0), ProgressionRule.levels(20.0, 40.0, 3, 1.0, 5))
    }

    @Test
    fun `after reaching established volume levels hold 4 weeks then follow the build step (AC 50)`() {
        val levels = ProgressionRule.levels(10.0, 40.0, 3, 1.0, 14)

        assertLevels(listOf(40.0, 40.0, 40.0, 40.0, 43.0, 43.0), levels.drop(8))
    }

    @Test
    fun `an established volume at or below current builds from current`() {
        assertLevels(ProgressionRule.levels(20.0, null, 3, 1.0, 6), ProgressionRule.levels(20.0, 15.0, 3, 1.0, 6))
    }

    @Test
    fun `no build weeks gives no levels`() {
        assertEquals(emptyList<Double>(), ProgressionRule.levels(20.0, null, 3, 1.0, 0))
    }

    @Test
    fun `a build rise is capped at 10 steps however many runs a week`() {
        // From 40, whose 30% is 12, more than the 10 steps.
        assertEquals(10.0, maxRise(40.0, null, 12, 1.0), tolerance)
        assertEquals(50.0, ProgressionRule.levels(40.0, null, 12, 1.0, 5).last(), tolerance)
    }

    @Test
    fun `a build rise is at most 30 percent of the level it rises from, each level still held, while regain tiers rise more`() {
        val mile = METERS_PER_MILE
        // 6 mi a week over 7 runs: seven 1 mi steps would make 13 mi, but 30% of 6 mi is 1.8 mi (user decision 2026-12-14).
        assertLevels(
            listOf(6.0, 6.0, 6.0, 6.0, 7.8, 7.8, 7.8, 7.8, 10.14).map { it * mile },
            ProgressionRule.levels(6 * mile, null, 7, mile, 9),
        )
        // Singles, 1 h a week over 3 runs of an 8 min step: 18 min, not 24.
        assertEquals(1080.0, maxRise(3600.0, null, 3, 480.0), tolerance)
        // A regain tier is no build rise: a third of 30 mi to a half is +50%.
        assertLevels(listOf(10.0, 10.0, 15.0, 15.0).map { it * mile }, ProgressionRule.levels(10 * mile, 30 * mile, 3, mile, 4))
        // A Post-race rebuild takes the whole rise.
        assertEquals(13 * mile, ProgressionRule.levels(6 * mile, null, 7, mile, 5, riseCapped = false).last(), tolerance)
    }

    @Test
    fun `the max rise below established volume reaches the next tier`() {
        assertEquals(20.0 - 40.0 / 3, maxRise(40.0 / 3, 40.0, 3, 1.0), tolerance)
    }

    @Test
    fun `a level a rounding error below a tier counts as having reached it`() {
        val justBelow = Math.nextDown((1.0 / 3) * 40.0)
        assertLevels(listOf(justBelow, justBelow, 20.0, 20.0), ProgressionRule.levels(justBelow, 40.0, 3, 1.0, 4))
        assertEquals(20.0 - justBelow, maxRise(justBelow, 40.0, 3, 1.0), tolerance)
        assertEquals(43.0, maxRise(Math.nextDown(40.0), 40.0, 3, 1.0) + Math.nextDown(40.0), tolerance)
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
        established: Double?,
        runsPerWeek: Int,
        step: Double,
    ): Double = ProgressionRule.allowedAfter(previous, Int.MAX_VALUE, established, runsPerWeek, step) - previous
}
