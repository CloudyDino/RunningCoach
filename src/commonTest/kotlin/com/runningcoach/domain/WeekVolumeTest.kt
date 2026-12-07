package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class WeekVolumeTest {
    @Test
    fun `weekly volumes include only runs with positive distance and keep empty weeks`() {
        fun activity(
            id: String,
            date: LocalDateTime,
            type: String,
            distance: Double?,
            time: Int?,
        ) = RunActivity(id, date, type, distance, time, time, false, null)

        val runs =
            listOf(
                activity("one", LocalDateTime(2028, 2, 29, 7, 0), "Run", 5000.0, 1500),
                activity("two", LocalDateTime(2028, 3, 5, 7, 0), "Run", 7000.0, null),
                activity("ride", LocalDateTime(2028, 3, 1, 7, 0), "Ride", 9000.0, 1000),
                activity("zero", LocalDateTime(2028, 3, 2, 7, 0), "Run", 0.0, 1000),
            )
        assertEquals(
            listOf(
                WeekVolume(LocalDate(2028, 2, 28), 12000.0, 1500, 2),
                WeekVolume(LocalDate(2028, 3, 6), 0.0, 0, 0),
            ),
            weeklyVolumes(runs, LocalDate(2028, 2, 29), LocalDate(2028, 3, 12)),
        )
    }

    @Test
    fun `a reversed week range returns no volumes`() {
        assertEquals(emptyList(), weeklyVolumes(emptyList(), LocalDate(2028, 3, 6), LocalDate(2028, 3, 5)))
    }
}
