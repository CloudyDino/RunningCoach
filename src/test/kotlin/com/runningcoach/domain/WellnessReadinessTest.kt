package com.runningcoach.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WellnessReadinessTest {
    private val today = LocalDate.of(2027, 3, 3)

    /** [days] days ending [last], alternating [base] − [swing] and [base] + [swing], so the spread is about [swing]. */
    private fun steady(
        base: Double,
        swing: Double,
        days: Long,
        last: LocalDate,
    ) = (0 until days).map { i -> last.minusDays(days - 1 - i) to base + if (i % 2 == 0L) -swing else swing }

    /** 28 baseline days around [base] ± [swing], then the last 7 days at [recent]. */
    private fun series(
        field: String,
        base: Double,
        swing: Double,
        recent: Double,
    ): WellnessSeries {
        val recentFrom = today.minusDays(6)
        val baseline = steady(base, swing, 28, recentFrom.minusDays(1))
        return WellnessSeries(field, baseline + (0..6L).map { recentFrom.plusDays(it) to recent })
    }

    @Test
    fun `the normal range is the 28 days before the last 7, their mean less and plus one standard deviation`() {
        val r = WellnessReadiness.reading(WellnessMetric.HRV, series("hrv", 60.0, 5.0, 61.0).points, today)

        val range = assertNotNull(r.range)
        assertEquals(60.0, range.mean, 1e-9)
        // 28 values at ±5: the sample deviation is 5 × √(28 / 27).
        assertEquals(60.0 - 5.0 * Math.sqrt(28.0 / 27), range.low, 1e-9)
        assertEquals(61.0, r.recent)
        assertEquals(RangePosition.WITHIN, r.position)
    }

    @Test
    fun `all three within their range is ready, and a value outside it on the better side still is`() {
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
    fun `any field outside its range on the worse side says take it easier`() {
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

    @Test
    fun `a field needs 3 of the last 7 days and 14 of the 28 before them, and the verdict two judged fields`() {
        val sparse = WellnessSeries("hrv", series("hrv", 60.0, 5.0, 60.0).points.filterIndexed { i, _ -> i < 28 && i % 2 == 0 })
        val r = WellnessReadiness.reading(WellnessMetric.HRV, sparse.points, today)
        // 14 baseline values make a range; no recent value makes no reading.
        assertNotNull(r.range)
        assertNull(r.recent)
        assertNull(r.position)

        val one = WellnessReadiness.assess(listOf(series("hrv", 60.0, 5.0, 60.0)), today)
        assertEquals(ReadinessVerdict.UNKNOWN, one.verdict)
        assertEquals(ReadinessVerdict.UNKNOWN, WellnessReadiness.assess(emptyList(), today).verdict)

        // One judged field outside on the worse side is still a reason to take it easier.
        assertEquals(ReadinessVerdict.EASIER, WellnessReadiness.assess(listOf(series("restingHR", 48.0, 2.0, 55.0)), today).verdict)
    }

    @Test
    fun `values after today are ignored`() {
        val future = series("hrv", 60.0, 5.0, 60.0).let { s -> s.copy(points = s.points + (today.plusDays(1) to 10.0)) }
        val r = WellnessReadiness.reading(WellnessMetric.HRV, future.points, today)
        assertEquals(60.0, r.recent)
        assertTrue(r.position == RangePosition.WITHIN)
    }
}
