package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GoalPredictionCommonTest {
    @Test
    fun predictionsUseTheSameGainAndBoundaries() {
        assertEquals(
            listOf(0, 1, 1, 2, 2, 0),
            listOf(7, 8, 15, 16, 30, null).map { assertNotNull(GoalPrediction.predict(40.0, 5000.0, it)).gain },
        )
        assertNull(GoalPrediction.predict(200.0, METERS_PER_MILE, 16))
        assertNull(GoalPrediction.predict(90.0, MARATHON_M, 0))
    }

    @Test
    fun awayTimeRoundsTowardPositiveInfinity() {
        assertEquals(3060, GoalPrediction.withAway(3000, 2))
        assertEquals(3032, GoalPrediction.withAway(3001, 1))
        assertEquals(3000, GoalPrediction.withAway(3000, 0))
        assertEquals(-3031, GoalPrediction.withAway(-3001, 1))
        assertEquals(0, GoalPrediction.withAway(1, -101))
    }
}
