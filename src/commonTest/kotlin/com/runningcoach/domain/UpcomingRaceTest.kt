package com.runningcoach.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The upcoming calendar race and its distance (SPEC AC 150, 151). */
class UpcomingRaceTest {
    private val today = LocalDate(2027, 3, 3)
    private val defaultStart = defaultPlanStart(today)

    private fun event(
        id: Long,
        category: String,
        date: LocalDate,
        type: String? = "Run",
        distanceM: Double? = null,
        distanceTargetM: Double? = null,
    ) = CalendarEvent(
        id,
        category,
        date,
        "Race $id",
        null,
        null,
        type = type,
        distanceM = distanceM,
        distanceTargetM = distanceTargetM,
    )

    @Test
    fun `the earliest in-range running RACE_A after today wins, else RACE_B, never RACE_C (AC 150)`() {
        val inRange = defaultStart.plus(12, DateTimeUnit.WEEK)
        val raceAToday = event(1, CalendarEvent.RACE_A, today)
        val raceASoon = event(2, CalendarEvent.RACE_A, today.plus(3, DateTimeUnit.DAY))
        val raceAFar = event(3, CalendarEvent.RACE_A, defaultStart.plus(40, DateTimeUnit.WEEK))
        val raceARide = event(4, CalendarEvent.RACE_A, inRange, type = "Ride")
        val raceC = event(5, RACE_C, inRange.minus(2, DateTimeUnit.WEEK))
        val raceB = event(6, CalendarEvent.RACE_B, inRange.minus(1, DateTimeUnit.WEEK))
        val raceA = event(7, CalendarEvent.RACE_A, inRange.plus(1, DateTimeUnit.WEEK), type = null)

        assertEquals(raceA, UpcomingRace.find(listOf(raceAToday, raceASoon, raceAFar, raceARide, raceC, raceB, raceA), today))
        assertEquals(raceB, UpcomingRace.find(listOf(raceAToday, raceASoon, raceAFar, raceARide, raceC, raceB), today))
        assertNull(UpcomingRace.find(listOf(raceAToday, raceASoon, raceAFar, raceARide, raceC), today))
        // Of two in-range RACE_A events the earlier wins, and a trail run counts.
        val trail = event(8, CalendarEvent.RACE_A, inRange, type = "TrailRun")
        assertEquals(trail, UpcomingRace.find(listOf(raceA, trail), today))
        // The first and last dates of the 6-30 week range are in it.
        val first = event(9, CalendarEvent.RACE_A, defaultStart.plus(5, DateTimeUnit.WEEK))
        val last = event(10, CalendarEvent.RACE_A, defaultStart.plus(29, DateTimeUnit.WEEK))
        assertEquals(first, UpcomingRace.find(listOf(first), today))
        assertEquals(last, UpcomingRace.find(listOf(last), today))
        assertNull(UpcomingRace.find(listOf(event(11, CalendarEvent.RACE_A, defaultStart.plus(4, DateTimeUnit.WEEK))), today))
    }

    @Test
    fun `the distance is distance, else distance_target, snapped to a standard distance within 5 percent (AC 151)`() {
        val date = defaultStart.plus(12, DateTimeUnit.WEEK)
        val distance = {
            d: Double?,
            target: Double?,
            ->
            UpcomingRace.distanceM(event(1, CalendarEvent.RACE_A, date, distanceM = d, distanceTargetM = target))
        }

        assertEquals(HALF_MARATHON_M, distance(0.0, 21100.0))
        assertNull(distance(0.0, 30000.0))
        assertEquals(TEN_K_M, distance(10000.0, 21100.0))
        assertEquals(FIVE_K_M, distance(5200.0, null))
        assertEquals(MARATHON_M, distance(null, 42000.0))
        assertNull(distance(null, null))
        assertNull(distance(0.0, 0.0))
    }

    private companion object {
        // intervals.icu's lowest race priority, which the plan builder never reads.
        const val RACE_C = "RACE_C"
    }
}
