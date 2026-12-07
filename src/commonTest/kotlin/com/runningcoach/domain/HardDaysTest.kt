package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardDaysTest {
    @Test
    fun `neighbouring hard days exclude the placed workout and easy runs`() {
        fun workout(
            id: Long,
            date: LocalDate,
            kind: WorkoutKind,
        ) = ClassifiedWorkout(PlanWorkout(id, 1, 0, "Run", null, null), date, 0, kind, emptyMap(), emptyMap(), 0.0, false, false, true)

        val placed = workout(1, LocalDate(2028, 2, 29), WorkoutKind.QUALITY)
        assertFalse(hardDaysNextTo(placed, placed))
        assertTrue(hardDaysNextTo(placed, workout(2, LocalDate(2028, 3, 1), WorkoutKind.LONG)))
        assertFalse(hardDaysNextTo(placed, workout(3, LocalDate(2028, 3, 1), WorkoutKind.EASY)))
        assertFalse(hardDaysNextTo(placed, workout(4, LocalDate(2028, 3, 2), WorkoutKind.LONG)))
    }

    @Test
    fun `race window has inclusive race day and exclusive earlier boundary`() {
        val method = DanielsMethod()
        val race = LocalDate(2028, 3, 5)
        assertTrue(HardDays.inRaceWindow(method, WorkoutKind.QUALITY, LocalDate(2028, 3, 2), race, null))
        assertFalse(HardDays.inRaceWindow(method, WorkoutKind.QUALITY, LocalDate(2028, 3, 1), race, null))
        assertTrue(HardDays.inRaceWindow(method, WorkoutKind.QUALITY, race, race, null))
        assertFalse(HardDays.inRaceWindow(method, WorkoutKind.QUALITY, LocalDate(2028, 3, 6), race, null))
        assertFalse(HardDays.inRaceWindow(method, WorkoutKind.EASY, race, race, null))
    }

    @Test
    fun `race week can change the long-run window`() {
        val race = LocalDate(2028, 3, 5)
        val shape = RaceWeekShape(longRunDaysBefore = 2)
        assertTrue(HardDays.inRaceWindow(SinglesMethod(), WorkoutKind.LONG, LocalDate(2028, 3, 4), race, shape))
        assertFalse(HardDays.inRaceWindow(SinglesMethod(), WorkoutKind.LONG, LocalDate(2028, 3, 3), race, shape))
    }
}
