package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class RealignDiffTest {
    @Test
    fun `compares weeks in order across a year boundary including empty weeks`() {
        val current = listOf(DiffWorkout(LocalDate(2026, 12, 31), "Easy", 3.0))
        val proposed = listOf(DiffWorkout(LocalDate(2027, 1, 11), "Long", 5.0))
        assertEquals(
            listOf(
                PlanDiffLine("28 Dec", "3 · Easy", "No workouts"),
                PlanDiffLine("4 Jan", "No workouts", "No workouts"),
                PlanDiffLine("11 Jan", "No workouts", "5 · Long"),
            ),
            realignDiff(current, proposed, LocalDate(2026, 12, 30)) { it.toInt().toString() },
        )
    }

    @Test
    fun `empty plans show one empty week`() {
        assertEquals(
            listOf(PlanDiffLine("28 Dec", "No workouts", "No workouts")),
            realignDiff(emptyList(), emptyList(), LocalDate(2026, 12, 31)) { it.toString() },
        )
    }
}
