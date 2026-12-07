package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class ChangeableDayTest {
    @Test
    fun `only a run today moves the first changeable day to tomorrow`() {
        val today = LocalDate(2028, 2, 29)
        val run = RunActivity("1", LocalDateTime(2028, 2, 29, 8, 0), "Run", 0.0, null, null, false, null)
        assertEquals(today, firstChangeableDay(today, emptyList()))
        assertEquals(today, firstChangeableDay(today, listOf(run.copy(type = "Ride"))))
        assertEquals(today, firstChangeableDay(today, listOf(run.copy(startDateLocal = LocalDateTime(2028, 2, 28, 8, 0)))))
        assertEquals(LocalDate(2028, 3, 1), firstChangeableDay(today, listOf(run)))
    }
}
