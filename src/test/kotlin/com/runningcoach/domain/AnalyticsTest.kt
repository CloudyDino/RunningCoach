package com.runningcoach.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyticsTest {
    private val monday = LocalDate.of(2027, 3, 1)

    private fun activity(
        date: LocalDate,
        distanceM: Double?,
        movingTimeSec: Int = 1800,
        type: String = "Run",
    ) = RunActivity(
        id = "i$date$type$distanceM",
        startDateLocal = date.atTime(7, 0),
        type = type,
        distanceM = distanceM,
        movingTimeSec = movingTimeSec,
        elapsedTimeSec = movingTimeSec,
        race = false,
        pairedEventId = null,
    )

    private val runs =
        listOf(
            activity(monday, 8000.0, 2400, "Run"),
            activity(monday.plusDays(3), 5000.0, 1500, "TrailRun"),
            activity(monday.plusDays(6), 3000.0, 900, "VirtualRun"),
            activity(monday.plusDays(7), 10000.0, 3000),
        )

    @Test
    fun `weekly volume sums distance, moving time and run count per Monday week and ignores rides (AC 1)`() {
        val withRide = runs + activity(monday.plusDays(2), 40000.0, 5400, "Ride")

        val weeks = Analytics.weeklyVolumes(withRide, monday.plusDays(2), monday.plusDays(8))

        assertEquals(listOf(WeekVolume(monday, 16000.0, 4800, 3), WeekVolume(monday.plusWeeks(1), 10000.0, 3000, 1)), weeks)
    }

    @Test
    fun `null and zero distance activities leave every weekly total unchanged (AC 2)`() {
        val noisy = runs + activity(monday.plusDays(1), null, 600) + activity(monday.plusDays(2), 0.0, 600)

        assertEquals(
            Analytics.weeklyVolumes(runs, monday, monday.plusWeeks(1)),
            Analytics.weeklyVolumes(noisy, monday, monday.plusWeeks(1)),
        )
    }

    @Test
    fun `wellness has one sorted series per field present in any record and none for all-null fields (AC 3)`() {
        val records =
            listOf(
                WellnessRecord(monday.plusDays(1), mapOf("sleepSecs" to 27000.0, "hrv" to 52.0)),
                WellnessRecord(monday, mapOf("restingHR" to 48.0, "hrv" to 50.0, "sleepScore" to 80.0)),
                WellnessRecord(monday.plusDays(2), emptyMap()),
            )

        val series = Analytics.wellnessSeries(records)

        assertEquals(listOf("hrv", "restingHR", "sleepScore", "sleepSecs"), series.map { it.field })
        assertEquals(listOf(monday to 50.0, monday.plusDays(1) to 52.0), series.first().points)
    }

    @Test
    fun `the effective ceiling is the override, else the applied plan's stored peak, else its highest week (AC 147)`() {
        // Weeks of 5 and 8 mi.
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 0, listOf(RuleFixtures.easyMi(5.0))),
                    RuleFixtures.workout(2, 7, listOf(RuleFixtures.easyMi(8.0))),
                ),
            )

        assertEquals(1.0, Analytics.effectiveCeiling(1.0, plan, 2.0))
        assertEquals(1.0, Analytics.effectiveCeiling(1.0, null, 2.0))
        assertEquals(2.0, Analytics.effectiveCeiling(null, plan, 2.0))
        // An external plan, or a record written before peaks were stored: the plan's own highest week.
        assertEquals(RuleFixtures.mi(8.0), assertNotNull(Analytics.effectiveCeiling(null, plan, null)), 1e-6)
    }

    @Test
    fun `a plan that is not applied sets no effective ceiling, whatever its record stores (AC 147)`() {
        assertNull(Analytics.effectiveCeiling(null, null, 2.0))
        assertNull(Analytics.effectiveCeiling(null, null, null))
    }

    // A Wednesday whose 4 completed weeks start at `monday`; the last of them, monday + 3 weeks, has no run.
    private val volumeToday = monday.plusWeeks(4).plusDays(2)
    private val lastWeek = monday.plusWeeks(3)
    private val threeRunWeeks = (0L..2L).map { activity(monday.plusWeeks(it), 10000.0, 3000) }

    private fun span(
        kind: SpanKind,
        first: LocalDate,
        last: LocalDate,
    ) = CalendarSpan(1, kind, first, last, kind.name, null)

    @Test
    fun `current volume leaves out a zero week overlapping a sick span or an open injury report (AC 40)`() {
        val sick = listOf(span(SpanKind.SICK, lastWeek.minusDays(2), lastWeek))
        val openReport = listOf(InjuryReport(lastWeek.plusDays(4), "calf", null))
        val holidayOnRunWeek = listOf(span(SpanKind.HOLIDAY, monday, monday.plusDays(1)))

        assertEquals(10000.0, Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, sick, emptyList()))
        assertEquals(3000.0, Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.TIME_SEC, emptyList(), openReport))
        assertEquals(
            7500.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, holidayOnRunWeek, emptyList()),
        )
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SpanKind::class)
    fun `current volume leaves out a zero week whose last day an absence span touches (AC 40)`(kind: SpanKind) {
        val touchesSunday = listOf(span(kind, lastWeek.plusDays(6), lastWeek.plusDays(9)))

        assertEquals(
            10000.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, touchesSunday, emptyList()),
        )
    }

    @Test
    fun `current volume leaves out a zero week whose Monday a resolved report reaches (AC 40)`() {
        val resolvedOnMonday = listOf(InjuryReport(lastWeek.minusDays(10), "achilles", lastWeek))

        assertEquals(
            10000.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, emptyList(), resolvedOnMonday),
        )
    }

    @Test
    fun `current volume counts a zero week when the span ends the Sunday before it (AC 41)`() {
        val endsBefore = listOf(span(SpanKind.INJURED, lastWeek.minusDays(5), lastWeek.minusDays(1)))

        assertEquals(7500.0, Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, endsBefore, emptyList()))
    }

    @Test
    fun `current volume counts a zero week with no span or a report resolved before it (AC 41)`() {
        val resolvedEarlier = listOf(InjuryReport(monday.minusWeeks(2), "shin", monday.minusDays(1)))

        assertEquals(7500.0, Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, emptyList(), emptyList()))
        assertEquals(
            7500.0,
            Analytics.currentVolume(threeRunWeeks, volumeToday, VolumeUnit.DISTANCE_M, emptyList(), resolvedEarlier),
        )
    }

    @Test
    fun `a report or injured span touching any of the last 12 weeks is a recent injury (AC 150)`() {
        val windowStart = monday.minusWeeks(Analytics.RECENT_INJURY_WEEKS)

        assertTrue(Analytics.recentInjury(listOf(InjuryReport(monday.minusWeeks(30), "knee", null)), emptyList(), monday))
        assertTrue(Analytics.recentInjury(listOf(InjuryReport(monday.minusWeeks(20), "knee", windowStart)), emptyList(), monday))
        assertTrue(Analytics.recentInjury(emptyList(), listOf(span(SpanKind.INJURED, windowStart.minusDays(9), windowStart)), monday))
        assertTrue(Analytics.recentInjury(emptyList(), listOf(span(SpanKind.INJURED, monday, monday.plusDays(4))), monday))
    }

    @Test
    fun `an injury ended before the 12 weeks, a later one, or a sick or holiday span is no recent injury (AC 150)`() {
        val dayBefore = monday.minusWeeks(Analytics.RECENT_INJURY_WEEKS).minusDays(1)

        assertFalse(Analytics.recentInjury(listOf(InjuryReport(dayBefore.minusDays(5), "knee", dayBefore)), emptyList(), monday))
        assertFalse(Analytics.recentInjury(emptyList(), listOf(span(SpanKind.INJURED, dayBefore.minusDays(5), dayBefore)), monday))
        assertFalse(Analytics.recentInjury(listOf(InjuryReport(monday.plusDays(1), "knee", null)), emptyList(), monday))
        assertFalse(
            Analytics.recentInjury(
                emptyList(),
                listOf(span(SpanKind.SICK, monday.minusDays(3), monday), span(SpanKind.HOLIDAY, monday.minusDays(9), monday)),
                monday,
            ),
        )
    }

    @Test
    fun `the volume basis is current, established and longest recent volume, and a recent injury turns regain off (AC 150)`() {
        // 30 km weeks 30 to 28 weeks back, beyond a 26-week read, then the three 10 km weeks and a sick week.
        val older = (28L..30L).map { activity(monday.minusWeeks(it - 4), 30000.0, 9000) }
        val history = older + threeRunWeeks
        val sick = listOf(span(SpanKind.SICK, lastWeek, lastWeek.plusDays(2)))
        val calf = listOf(InjuryReport(monday, "calf", monday.plusDays(10)))

        val healthy = Analytics.volumeBasis(history, volumeToday, VolumeUnit.DISTANCE_M, emptyList(), sick)
        val injured = Analytics.volumeBasis(history, volumeToday, VolumeUnit.DISTANCE_M, calf, sick)

        assertEquals(ProgressionBasis(10000.0, 30000.0, recentInjury = false, recentLongestRun = 10000.0), healthy)
        assertEquals(30000.0, healthy.regainVolume)
        assertTrue(injured.recentInjury)
        assertNull(injured.regainVolume)
    }

    @Test
    fun `current volume is absent without a run in the last 4 completed weeks (AC 42)`() {
        val outside = listOf(activity(monday.minusDays(1), 10000.0), activity(volumeToday.minusDays(1), 10000.0))

        assertNull(Analytics.currentVolume(outside, volumeToday, VolumeUnit.DISTANCE_M, emptyList(), emptyList()))
        assertNull(Analytics.currentVolume(emptyList(), volumeToday, VolumeUnit.TIME_SEC, emptyList(), emptyList()))
    }

    @Test
    fun `established volume is the largest 3-week minimum over the last 52 completed weeks (AC 43)`() {
        val currentWeek = monday.plusWeeks(60)

        fun weekAgo(
            weeks: Long,
            distanceM: Double,
        ) = activity(currentWeek.minusWeeks(weeks), distanceM, (distanceM / 4).toInt())

        val history =
            listOf(30000.0, 32000.0, 31000.0).mapIndexed { i, d -> weekAgo(20L - i, d) } +
                listOf(50000.0, 45000.0, 10000.0).mapIndexed { i, d -> weekAgo(8L - i, d) } +
                (53L..55L).map { weekAgo(it, 90000.0) } +
                activity(currentWeek, 90000.0)

        assertEquals(30000.0, Analytics.establishedVolume(history, currentWeek.plusDays(3), VolumeUnit.DISTANCE_M))
        assertEquals(7500.0, Analytics.establishedVolume(history, currentWeek.plusDays(3), VolumeUnit.TIME_SEC))
        assertNull(Analytics.establishedVolume(listOf(weekAgo(5, 20000.0)), currentWeek, VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `established volume counts the week 52 weeks back but not the week before it (AC 43)`() {
        val currentWeek = monday.plusWeeks(60)
        val run = { weeks: Long, distanceM: Double -> activity(currentWeek.minusWeeks(weeks), distanceM) }
        val oldest = (50L..52L).map { run(it, 24000.0) }
        val spillsOver = (51L..53L).map { run(it, 24000.0) } + run(50, 8000.0)

        assertEquals(24000.0, Analytics.establishedVolume(oldest, currentWeek, VolumeUnit.DISTANCE_M))
        assertEquals(8000.0, Analytics.establishedVolume(spillsOver, currentWeek, VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `established volume ignores a partial current week that would complete a window (AC 43)`() {
        val currentWeek = monday.plusWeeks(60)
        val runs = (0L..2L).map { activity(currentWeek.minusWeeks(it), 20000.0) }

        assertNull(Analytics.establishedVolume(runs, currentWeek.plusDays(3), VolumeUnit.DISTANCE_M))
    }

    @Test
    fun `recent longest run is the longest counted run of the last 4 completed weeks`() {
        val history =
            threeRunWeeks +
                activity(monday.plusDays(2), 16000.0, 2900) +
                activity(lastWeek, 50000.0, 9000, "Ride") +
                activity(volumeToday, 30000.0, 9000) +
                activity(monday.minusDays(1), 40000.0, 12000)

        assertEquals(16000.0, Analytics.recentLongestRun(history, volumeToday, VolumeUnit.DISTANCE_M))
        assertEquals(3000.0, Analytics.recentLongestRun(history, volumeToday, VolumeUnit.TIME_SEC))
        assertNull(Analytics.recentLongestRun(emptyList(), volumeToday, VolumeUnit.DISTANCE_M))
    }
}
