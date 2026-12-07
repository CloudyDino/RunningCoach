package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NewTerritoryMathTest {
    @Test
    fun `cap never lowers current volume`() {
        assertEquals(30.0, newTerritoryCap(20.0, 25.0))
        assertEquals(35.0, newTerritoryCap(20.0, 35.0))
    }

    @Test
    fun `only an early rise above prior peak is flagged`() {
        val levels = listOf(15.0, 20.0, 20.0, 25.0, 25.0, 25.0, 25.0)
        assertEquals(4, shortNewTerritoryHoldWeek(levels, 7, 40.0, 15.0, 0.0))
        assertNull(shortNewTerritoryHoldWeek(levels, 7, 20.0, 15.0, 0.0))
        assertNull(shortNewTerritoryHoldWeek(levels, 3, 40.0, 15.0, 0.0))
    }
}
