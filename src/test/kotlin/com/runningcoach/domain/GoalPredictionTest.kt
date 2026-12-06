package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import kotlin.math.ceil
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The goal-time prediction (SPEC AC 165, 168, 169, 175, 217), called directly with plain values. */
class GoalPredictionTest {
    @Test
    fun `the gain is a VDOT per 8 full weeks, at most 2, and none without a race date (AC 168)`() {
        val anchorVdot = AnchorSelector.anchorVdot(PlanFixtures.FIVE_K_ANCHOR)
        assertEquals(
            listOf(0, 1, 1, 2, 2, 0),
            listOf(7, 8, 15, 16, 30, null).map { assertNotNull(GoalPrediction.predict(anchorVdot, FIVE_K_M, it)).gain },
        )
    }

    @Test
    fun `each standard distance's goal is the anchor VDOT plus the gain's race time, rounded up (AC 169)`() {
        val anchorVdot = AnchorSelector.anchorVdot(PlanFixtures.FIVE_K_ANCHOR)
        for (distance in AnchorSelector.STANDARD_DISTANCES_M) {
            for ((weeks, gain) in listOf(7 to 0, 8 to 1, 16 to 2)) {
                val expected = ceil(checkNotNull(Vdot.raceTimeSecOrNull(anchorVdot + gain, distance))).toInt()

                assertEquals(
                    GoalPrediction.Result(expected, anchorVdot + gain, gain),
                    GoalPrediction.predict(anchorVdot, distance, weeks),
                    "$distance m in $weeks weeks",
                )
            }
        }
        // The 25:00 5K itself, with no gain, predicts 25:00.
        assertEquals(1500, assertNotNull(GoalPrediction.predict(anchorVdot, FIVE_K_M, null)).timeSec)
    }

    @Test
    fun `a VDOT the race-time table cannot resolve predicts nothing and never throws (AC 175)`() {
        assertNull(GoalPrediction.predict(UNRESOLVABLE_VDOT, METERS_PER_MILE, 16))
    }

    @Test
    fun `time away slows the prediction 1 percent a week, rounded up (AC 217)`() {
        assertEquals(3060, GoalPrediction.withAway(3000, 2))
        assertEquals(3032, GoalPrediction.withAway(3001, 1))
        assertEquals(3000, GoalPrediction.withAway(3000, 0))
    }

    @Test
    fun `portable rounding matches the former JVM calculation`() {
        val seconds = listOf(Int.MIN_VALUE, -3001, -1, 0, 1, 3001, Int.MAX_VALUE)
        val weeks = listOf(Int.MIN_VALUE, -101, -100, -1, 0, 1, Int.MAX_VALUE)
        for (value in seconds) {
            for (week in weeks) {
                assertEquals(Math.ceilDiv(value.toLong() * (100 + week), 100).toInt(), GoalPrediction.withAway(value, week))
            }
        }
    }

    private companion object {
        // A mile faster than the race-time solver's shortest time.
        const val UNRESOLVABLE_VDOT = 200.0
    }
}
