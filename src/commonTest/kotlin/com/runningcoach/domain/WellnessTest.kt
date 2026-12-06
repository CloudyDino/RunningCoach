package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class WellnessTest {
    @Test
    fun recordsBecomeSortedSeriesWithoutMissingFields() {
        val monday = LocalDate(2027, 3, 1)
        val tuesday = LocalDate(2027, 3, 2)
        val records =
            listOf(
                WellnessRecord(tuesday, mapOf("sleepSecs" to 27000.0, "hrv" to 52.0)),
                WellnessRecord(monday, mapOf("restingHR" to 48.0, "hrv" to 50.0, "sleepScore" to 80.0)),
                WellnessRecord(LocalDate(2027, 3, 3), emptyMap()),
            )
        val series = wellnessSeries(records)
        assertEquals(listOf("hrv", "restingHR", "sleepScore", "sleepSecs"), series.map { it.field })
        assertEquals(listOf(monday to 50.0, tuesday to 52.0), series.first().points)
    }
}
