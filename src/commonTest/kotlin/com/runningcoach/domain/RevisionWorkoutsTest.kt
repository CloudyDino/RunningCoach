package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class RevisionWorkoutsTest {
    @Test
    fun `only future workouts are kept, replaced or removed in date order`() {
        fun workout(
            id: Long,
            name: String,
            description: String?,
        ) = PlanWorkout(id, 1, 0, name, description, null)
        val today = LocalDate(2027, 3, 8)
        val dated =
            listOf(
                workout(3, "Remove", "old") to LocalDate(2027, 3, 11),
                workout(2, "Old", "text") to LocalDate(2027, 3, 10),
                workout(1, "Protected", "text") to today,
                workout(4, "Keep", null) to LocalDate(2027, 3, 9),
            )
        val ops = listOf(RevisionOp.Remove(1), RevisionOp.Replace(2, "New", "new text"), RevisionOp.Remove(3))
        assertEquals(
            listOf(
                RevisionWorkout(1, LocalDate(2027, 3, 9), "Keep", ""),
                RevisionWorkout(2, LocalDate(2027, 3, 10), "New", "new text"),
            ),
            revisionWorkouts(dated, ops, today, today),
        )
    }
}
