package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GradedReturnTest {
    private val first = LocalDate(2027, 3, 1)

    private fun LocalDate.plusDays(days: Long): LocalDate = plus(days.toInt(), DateTimeUnit.DAY)

    private fun LocalDate.minusDays(days: Long): LocalDate = minus(days.toInt(), DateTimeUnit.DAY)

    /** The window after a [days]-day stretch from [first]. */
    private fun window(days: Int) = assertNotNull(GradedReturn.window(DateStretch(first, first.plusDays(days - 1L))))

    /** Each day of the window after a [days]-day stretch with its share. */
    private fun shares(days: Int): List<Double?> {
        val window = window(days)
        return (1..days).map { GradedReturn.share(window, window.first.plusDays(it - 1L)) }
    }

    @Test
    fun `1-2 days have no return, 3-5 are easy only, 6-28 return in halves and longer in thirds`() {
        val kinds = listOf(1, 2, 3, 5, 6, 28, 29, 35).map(GradedReturn::kind)

        assertEquals(
            listOf(
                ReturnKind.NONE,
                ReturnKind.NONE,
                ReturnKind.EASY_ONLY,
                ReturnKind.EASY_ONLY,
                ReturnKind.HALVES,
                ReturnKind.HALVES,
                ReturnKind.THIRDS,
                ReturnKind.THIRDS,
            ),
            kinds,
        )
        assertNull(GradedReturn.window(DateStretch(first, first.plusDays(1))))
        assertEquals(ReturnKind.EASY_ONLY, window(3).kind)
    }

    @Test
    fun `the window is as long as the stretch, from the day after it`() {
        val window = window(7)

        assertEquals(7, window.stretch.days)
        assertEquals(first.plusDays(7), window.first)
        assertEquals(first.plusDays(13), window.last)
        assertEquals(1, window.dayNumber(window.first))
        assertTrue(window.covers(window.last))
        assertFalse(window.covers(window.first.minusDays(1)))
        assertFalse(window.covers(window.last.plusDays(1)))
    }

    @Test
    fun `halves take 50 percent through day ceil d over 2, then 75`() {
        assertEquals(List(4) { 0.50 } + List(3) { 0.75 }, shares(7))
        assertEquals(List(3) { 0.50 } + List(3) { 0.75 }, shares(6))
    }

    @Test
    fun `thirds take 33, 50 then 75 percent, split at ceil d over 3 and ceil 2d over 3`() {
        assertEquals(List(12) { 0.33 } + List(12) { 0.50 } + List(11) { 0.75 }, shares(35))
        assertEquals(List(10) { 0.33 } + List(10) { 0.50 } + List(9) { 0.75 }, shares(29))
    }

    @Test
    fun `a date outside the window or in an easy-only window has no share`() {
        val halves = window(7)
        val easy = window(4)

        assertNull(GradedReturn.share(halves, halves.first.minusDays(1)))
        assertNull(GradedReturn.share(halves, halves.last.plusDays(1)))
        assertNull(GradedReturn.share(easy, easy.first))
        assertNull(
            GradedReturn
                .cap(
                    easy,
                    easy.first,
                    20.0,
                    4,
                    VolumeUnit.TIME_SEC,
                    DistanceUnit.MI,
                )?.times(ProgressionRule.roundingUnit(VolumeUnit.TIME_SEC, DistanceUnit.MI)),
        )
    }

    @Test
    fun `caps are the share of the pre-break week per run, floored to 0_1 mi or a whole minute`() {
        val window = window(7)
        val week = 20 * METERS_PER_MILE

        // 20 mi × 0.75 / 4 = 3.75 mi, down to 3.7; 20 mi × 0.50 / 4 = 2.5 mi exactly.
        assertEquals(
            3.7 * METERS_PER_MILE,
            assertNotNull(
                GradedReturn
                    .cap(
                        window,
                        window.last,
                        week,
                        4,
                        VolumeUnit.DISTANCE_M,
                        DistanceUnit.MI,
                    )?.times(ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)),
            ),
            1e-6,
        )
        assertEquals(
            2.5 * METERS_PER_MILE,
            assertNotNull(
                GradedReturn
                    .cap(
                        window,
                        window.first,
                        week,
                        4,
                        VolumeUnit.DISTANCE_M,
                        DistanceUnit.MI,
                    )?.times(ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)),
            ),
            1e-6,
        )
        // 200 min × 0.75 / 4 = 37.5 min, down to 37.
        assertEquals(
            37.0 * 60,
            GradedReturn
                .cap(
                    window,
                    window.last,
                    200.0 * 60,
                    4,
                    VolumeUnit.TIME_SEC,
                    DistanceUnit.MI,
                )?.times(ProgressionRule.roundingUnit(VolumeUnit.TIME_SEC, DistanceUnit.MI)),
        )
        assertEquals(METERS_PER_MILE / 10, ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI))
        assertEquals(60.0, ProgressionRule.roundingUnit(VolumeUnit.TIME_SEC, DistanceUnit.MI))
    }

    @Test
    fun `strides are allowed only in the last third of a thirds window`() {
        val thirds = window(35)
        val halves = window(28)

        assertFalse(GradedReturn.stridesAllowed(thirds, thirds.first.plusDays(23)))
        assertTrue(GradedReturn.stridesAllowed(thirds, thirds.first.plusDays(24)))
        assertTrue(GradedReturn.stridesAllowed(thirds, thirds.last))
        assertFalse(GradedReturn.stridesAllowed(thirds, thirds.last.plusDays(1)))
        assertFalse(GradedReturn.stridesAllowed(halves, halves.last))
    }

    @Test
    fun `the goal moves 1 percent per full week of 6-28 day stretches, stays when unchanged and asks for a new race past 28 days`() {
        assertEquals(GoalLine("Goal 50:00 → 51:00", 3060), GoalMove.line(3000, 3000, listOf(14)))
        assertEquals(GoalLine("Goal 50:00 stays", null), GoalMove.line(3000, 3000, listOf(6)))
        assertEquals(GoalLine("Goal 50:00: choose a new race", null), GoalMove.line(3000, 3000, listOf(35)))
        // Weeks add up over stretches; a 5-day stretch adds none, and a goal already moved from 50:00 stays.
        assertEquals(GoalLine("Goal 50:00 → 51:30", 3090), GoalMove.line(3000, 3000, listOf(14, 7, 5)))
        assertEquals(GoalLine("Goal 51:00 stays", null), GoalMove.line(3060, 3000, listOf(14)))
        assertEquals(2, GoalMove.weeksAway(20))
        // 52:30 × 1.01 = 53:01.5, half-up to 53:02.
        assertEquals(3182, GoalMove.movedSec(3150, 1))
    }
}
