package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WellnessReadinessTest {
    private val today = LocalDate(2027, 3, 3)

    /** [days] days ending [last], alternating [base] − [swing] and [base] + [swing], so the spread is about [swing]. */
    private fun steady(
        base: Double,
        swing: Double,
        days: Long,
        last: LocalDate,
    ) = (0 until days).map { i -> last.minus(days - 1 - i, DateTimeUnit.DAY) to base + if (i % 2 == 0L) -swing else swing }

    /** 28 baseline days around [base] ± [swing], then the last 7 days at [recent]. */
    private fun series(
        field: String,
        base: Double,
        swing: Double,
        recent: Double,
    ): WellnessSeries {
        val recentFrom = today.minus(6, DateTimeUnit.DAY)
        val baseline = steady(base, swing, 28, recentFrom.minus(1, DateTimeUnit.DAY))
        return WellnessSeries(field, baseline + (0..6L).map { recentFrom.plus(it, DateTimeUnit.DAY) to recent })
    }

    @Test
    fun normalRangeUsesPriorBaseline() {
        val r = WellnessReadiness.reading(WellnessMetric.HRV, series("hrv", 60.0, 5.0, 61.0).points, today)

        val range = assertNotNull(r.range)
        assertEquals(60.0, range.mean, 1e-9)
        // 28 values at ±5: the sample deviation is 5 × √(28 / 27).
        assertEquals(60.0 - 5.0 * sqrt(28.0 / 27), range.low, 1e-9)
        assertEquals(61.0, r.recent)
        assertEquals(RangePosition.WITHIN, r.position)
    }

    @Test
    fun withinAndBetterAreReady() {
        val ready =
            WellnessReadiness.assess(
                listOf(series("hrv", 60.0, 5.0, 61.0), series("restingHR", 48.0, 2.0, 48.0), series("sleepSecs", 27000.0, 1800.0, 27500.0)),
                today,
            )
        assertEquals(ReadinessVerdict.READY, ready.verdict)
        assertEquals(WellnessMetric.entries, ready.readings.map { it.metric })

        // HRV well above its range and resting HR well below are good signs, never a reason to ease off.
        val better =
            WellnessReadiness.assess(listOf(series("hrv", 60.0, 5.0, 75.0), series("restingHR", 48.0, 2.0, 42.0)), today)
        assertEquals(ReadinessVerdict.READY, better.verdict)
        assertFalse(better.readings.any { it.worse })
    }

    @Test
    fun worseMetricNeedsEasierTraining() {
        // Each field's baseline, spread, and a recent value outside its range on the worse side.
        val fields =
            listOf(
                Triple("hrv", 60.0 to 5.0, 50.0),
                Triple("restingHR", 48.0 to 2.0, 53.0),
                Triple("sleepSecs", 27000.0 to 1800.0, 24000.0),
            )
        for ((field, _, worse) in fields) {
            val all = fields.map { (f, base, w) -> series(f, base.first, base.second, if (f == field) w else base.first) }
            val readiness = WellnessReadiness.assess(all, today)
            assertEquals(ReadinessVerdict.EASIER, readiness.verdict, "$field at $worse")
            assertEquals(listOf(field), readiness.readings.filter { it.worse }.map { it.metric.key })
        }
    }

    /** [count] values of [value] on the days ending [last], one a day. */
    private fun days(
        count: Int,
        last: LocalDate,
        value: Double = 60.0,
    ) = (0 until count).map { last.minus(it, DateTimeUnit.DAY) to value }

    @Test
    fun minimumValuesAndWindowBoundaries() {
        val recentFrom = today.minus(6, DateTimeUnit.DAY)
        val baseline = steady(60.0, 5.0, 28, recentFrom.minus(1, DateTimeUnit.DAY))
        // 2 recent values give no recent value, 3 give their mean.
        assertNull(WellnessReadiness.reading(WellnessMetric.HRV, baseline + days(2, today), today).recent)
        assertEquals(60.0, WellnessReadiness.reading(WellnessMetric.HRV, baseline + days(3, today), today).recent)
        // 13 baseline values give no range, 14 give one.
        val recent = days(7, today)
        assertNull(WellnessReadiness.reading(WellnessMetric.HRV, baseline.takeLast(13) + recent, today).range)
        assertNotNull(WellnessReadiness.reading(WellnessMetric.HRV, baseline.takeLast(14) + recent, today).range)
        // The baseline is exactly the 28 days before the recent ones: a value the day before them changes nothing.
        val before = recentFrom.minus(WellnessReadiness.BASELINE_DAYS + 1, DateTimeUnit.DAY) to 500.0
        assertEquals(
            WellnessReadiness.reading(WellnessMetric.HRV, baseline + recent, today).range,
            WellnessReadiness.reading(WellnessMetric.HRV, listOf(before) + baseline + recent, today).range,
        )

        val one = WellnessReadiness.assess(listOf(series("hrv", 60.0, 5.0, 60.0)), today)
        assertEquals(ReadinessVerdict.UNKNOWN, one.verdict)
        assertEquals(ReadinessVerdict.UNKNOWN, WellnessReadiness.assess(emptyList(), today).verdict)

        // One judged field outside on the worse side is still a reason to take it easier.
        assertEquals(ReadinessVerdict.EASIER, WellnessReadiness.assess(listOf(series("restingHR", 48.0, 2.0, 55.0)), today).verdict)
    }

    @Test
    fun minimumSpreadPreventsOverreaction() {
        val recentFrom = today.minus(6, DateTimeUnit.DAY)
        // Every baseline day at 48 bpm: no spread at all, so the range is 48 ± 2.
        val constant = days(28, recentFrom.minus(1, DateTimeUnit.DAY), 48.0)
        val oneBeatMore = days(6, today, 48.0) + (recentFrom to 49.0)
        val steady = WellnessReadiness.reading(WellnessMetric.RESTING_HR, constant + oneBeatMore, today)
        assertEquals(NormalRange(48.0, 46.0, 50.0), steady.range)
        assertEquals(RangePosition.WITHIN, steady.position)
        assertFalse(steady.worse)
        // 20 days at 48 and 8 at 49 spread by about half a beat: still 2 bpm either side of the mean.
        val wholeBeats = days(20, recentFrom.minus(1, DateTimeUnit.DAY), 48.0) + days(8, recentFrom.minus(21, DateTimeUnit.DAY), 49.0)
        val range = assertNotNull(WellnessReadiness.reading(WellnessMetric.RESTING_HR, wholeBeats + oneBeatMore, today).range)
        assertEquals(4.0, range.high - range.low, 1e-9)
        // HRV keeps 3 ms and sleep 20 minutes either side.
        val hrv =
            WellnessReadiness.reading(
                WellnessMetric.HRV,
                days(28, recentFrom.minus(1, DateTimeUnit.DAY), 60.0) + days(7, today),
                today,
            )
        assertEquals(NormalRange(60.0, 57.0, 63.0), hrv.range)
        val sleep = days(28, recentFrom.minus(1, DateTimeUnit.DAY), 27000.0)
        assertEquals(NormalRange(27000.0, 25800.0, 28200.0), WellnessReadiness.reading(WellnessMetric.SLEEP, sleep, today).range)
        // Past the floor, the range still says take it easier.
        val higher = days(7, today, 51.0)
        assertTrue(WellnessReadiness.reading(WellnessMetric.RESTING_HR, constant + higher, today).worse)
    }

    @Test
    fun futureValuesAreIgnored() {
        val future = series("hrv", 60.0, 5.0, 60.0).let { s -> s.copy(points = s.points + (today.plus(1, DateTimeUnit.DAY) to 10.0)) }
        val r = WellnessReadiness.reading(WellnessMetric.HRV, future.points, today)
        assertEquals(60.0, r.recent)
        assertEquals(RangePosition.WITHIN, r.position)
    }

    @Test
    fun leapDayIsIncludedInTheRecentWindow() {
        val date = LocalDate(2024, 3, 1)
        val points =
            listOf(
                LocalDate(2024, 2, 28) to 50.0,
                LocalDate(2024, 2, 29) to 60.0,
                date to 70.0,
            )
        assertEquals(60.0, WellnessReadiness.reading(WellnessMetric.HRV, points, date).recent)
    }
}
