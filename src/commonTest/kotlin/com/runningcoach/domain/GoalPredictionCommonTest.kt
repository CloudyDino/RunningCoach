package com.runningcoach.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GoalPredictionCommonTest {
    @Test
    fun predictionsUseTheSameGainAndBoundaries() {
        assertEquals(
            listOf(0, 1, 1, 2, 2, 0),
            listOf(7, 8, 15, 16, 30, null).map { assertNotNull(GoalPrediction.predict(40.0, 5000.0, it)).gain },
        )
        assertNull(GoalPrediction.predict(200.0, METERS_PER_MILE, 16))
    }

    @Test
    fun aSlowRunnerGetsAPredictionAndNoRunnerPastTheFastestPlausibleOne() {
        // VDOT 27 is a real runner below Daniels' table; past VDOT 100, faster than any runner, no time is extrapolated.
        assertNotNull(GoalPrediction.predict(27.0, 10000.0, 16))
        assertNotNull(GoalPrediction.predict(100.0, 42195.0, null))
        assertNull(GoalPrediction.predict(99.0, 42195.0, 16))
    }

    @Test
    fun noPredictionUnderTheSlowestPlausibleVdot() {
        // VDOT 10 is the slowest runner's fitness RunningCoach predicts for (user decision 2026-12-14); 9.9 is no runner's.
        assertTrue(Vdot.isPlausible(10.0))
        assertFalse(Vdot.isPlausible(9.9))
        assertNotNull(GoalPrediction.predict(10.0, 5000.0, null))
        assertNull(GoalPrediction.predict(9.9, 5000.0, null))
        // Its paces are still solved: only the prediction is refused.
        assertNotNull(Vdot.raceTimeSecOrNull(9.9, 5000.0))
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
