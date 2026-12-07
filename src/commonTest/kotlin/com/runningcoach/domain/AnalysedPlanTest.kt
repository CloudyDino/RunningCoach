package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class AnalysedPlanTest {
    @Test
    fun `partial lead-in and week volumes use the classified workouts`() {
        val start = LocalDate(2027, 3, 1)
        val workouts =
            listOf(
                classified(1, start, 0, 4.0),
                classified(2, LocalDate(2027, 3, 8), 1, 6.0),
                classified(3, LocalDate(2027, 3, 10), 1, 3.0),
            )
        val plan =
            AnalysedPlan(
                FolderSnapshot(7, "Plan", start),
                DanielsMethod(),
                emptyMap(),
                workouts,
                requestedStartDate = LocalDate(2027, 3, 4),
            )

        assertEquals(1, plan.leadInWeeks)
        assertEquals(2, plan.weekCount)
        assertEquals(workouts.drop(1), plan.week(1))
        assertEquals(9.0, plan.weekVolume(1))
        assertEquals(0.0, plan.weekVolume(2))
        assertEquals(workouts.map { FolderWorkout(it.workout.day, it.date, "Easy", "") }, plan.folderWorkouts())
        assertEquals(0, plan.copy(requestedStartDate = start).leadInWeeks)
        assertEquals(0, plan.copy(requestedStartDate = null).leadInWeeks)
    }

    private fun classified(
        id: Long,
        date: LocalDate,
        week: Int,
        volume: Double,
    ) = ClassifiedWorkout(
        PlanWorkout(id, 7, 0, "Easy", null, null),
        date,
        week,
        WorkoutKind.EASY,
        emptyMap(),
        emptyMap(),
        volume,
        false,
        false,
        true,
    )
}
