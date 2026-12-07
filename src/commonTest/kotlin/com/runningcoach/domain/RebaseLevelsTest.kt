package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class RebaseLevelsTest {
    @Test
    fun `levels preserve earlier and later boundaries including lead in`() {
        val levels = WeekLevels(10.0, listOf(20.0, 30.0))
        val first = LocalDate(2027, 3, 8)
        assertEquals(
            WeekLevels(20.0, listOf(30.0, 30.0, 30.0), leadIn = 20.0, beforeLeadIn = 10.0),
            rebaseLevels(levels, first, LocalDate(2027, 3, 15), 3, true),
        )
        assertEquals(
            WeekLevels(10.0, listOf(10.0, 20.0, 30.0)),
            rebaseLevels(levels, first, LocalDate(2027, 3, 1), 3, false),
        )
    }

    @Test
    fun `empty prior levels use the prior baseline`() {
        val first = LocalDate(2027, 3, 8)
        assertEquals(
            WeekLevels(10.0, listOf(10.0, 10.0)),
            rebaseLevels(WeekLevels(10.0, emptyList()), first, first, 2, false),
        )
    }
}
