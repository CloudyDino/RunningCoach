package com.runningcoach.domain

import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals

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
    fun `default ceiling is the largest completed week in the lookback, ignoring the current partial week (AC 4)`() {
        val today = monday.plusWeeks(1).plusDays(2)
        val partialWeek = activity(monday.plusWeeks(1), 50000.0, 20000)
        val outsideLookback = activity(monday.minusWeeks(LOOKBACK_WEEKS.toLong()), 90000.0, 30000)
        val history = runs.take(3) + partialWeek + outsideLookback

        assertEquals(16000.0, Analytics.defaultVolumeCeiling(history, today, VolumeUnit.DISTANCE_M))
        assertEquals(4800.0, Analytics.defaultVolumeCeiling(history, today, VolumeUnit.TIME_SEC))
        assertEquals(0.0, Analytics.defaultVolumeCeiling(listOf(partialWeek), today, VolumeUnit.DISTANCE_M))
        assertEquals(0.0, Analytics.defaultVolumeCeiling(emptyList(), today, VolumeUnit.TIME_SEC))
    }

    @Test
    fun `a week counts toward the default ceiling only once its Sunday is before today (AC 4)`() {
        val sunday = monday.plusDays(6)
        val history = runs.take(3) + activity(monday.minusWeeks(1), 4000.0, 1200)

        assertEquals(4000.0, Analytics.defaultVolumeCeiling(history, sunday, VolumeUnit.DISTANCE_M))
        assertEquals(16000.0, Analytics.defaultVolumeCeiling(history, sunday.plusDays(1), VolumeUnit.DISTANCE_M))
    }
}
